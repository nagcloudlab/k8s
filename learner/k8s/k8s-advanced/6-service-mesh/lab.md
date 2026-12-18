# Lab 6 · Service Mesh with Istio

Put the voting app into a service mesh: encrypt every call, see every call, and steer traffic (canary, faults, timeouts) without changing the app.

## Concepts

**The problem**
- 5 services calling each other. Who encrypts those calls? Who retries a failed call? Who measures latency and errors per call? How do you send 10% of users to a new version?
- Without a mesh: every team adds TLS, retries, metrics and routing **to its own code**, in every language (Python, .NET, Node...)
- With a mesh: the **platform** does it, outside the code

**How: a proxy next to every Pod**

```
   ┌─────────── Pod: worker ───────────┐           ┌─────────── Pod: redis ────────────┐
   │  worker  ──►  Envoy (sidecar)     │ ══mTLS══► │  Envoy (sidecar)  ──►  redis      │
   └───────────────────────────────────┘           └───────────────────────────────────┘
                          ▲   config, certificates   ▲
                          └────────── istiod ────────┘
```

- **Data plane**: an Envoy proxy beside every Pod (**sidecar**). All traffic in and out passes through it.
- **Control plane**: **istiod**: pushes routing config to all proxies, and is the **certificate authority** that gives every workload an identity certificate.
- Traffic is redirected into the sidecar by iptables rules inside the Pod, set by an init container or (here) by the **Istio CNI** plug-in.
- **Ambient mode** (newer, no sidecars): a per-node proxy `ztunnel` for mTLS, plus optional `waypoint` proxies for L7. Same ideas, fewer proxies.

**Three things a mesh gives**

| | What | Istio objects |
|---|---|---|
| **Traffic management** | routing by weight or header, canary, retries, timeouts, fault injection, circuit breaking | `Gateway`, `VirtualService`, `DestinationRule` |
| **Security** | automatic **mTLS** between Pods, workload identity (SPIFFE), authorization by identity | `PeerAuthentication`, `AuthorizationPolicy` |
| **Observability** | metrics for every call (rate, errors, latency), a live service graph, traces | Prometheus, Kiali, Grafana, Jaeger |

**mTLS modes**
- `PERMISSIVE` (default): accept mTLS **and** plain text. Sidecars talk mTLS to each other automatically.
- `STRICT`: accept **only** mTLS. Clients outside the mesh are refused.

**Istio vs Linkerd**

| | Istio | Linkerd |
|---|---|---|
| Proxy | Envoy (C++), or ambient ztunnel | linkerd2-proxy (Rust), small and fast |
| Features | very broad: L7 routing, faults, gateways, egress control, VMs, multi-cluster | focused: mTLS, metrics, retries, traffic split |
| Complexity | more objects, more to learn | simpler, fewer knobs |
| Resources | heavier | lighter |
| mTLS | on by default (PERMISSIVE), STRICT optional | on by default |
| Traffic split | VirtualService weights | Gateway API HTTPRoute |
| Dashboard | Kiali | Linkerd Viz |
| Good for | rich traffic control, large platforms | "mTLS and golden metrics with little effort" |

- Both are CNCF graduated. The concepts of this lab (sidecar, mTLS, splits, metrics) are the same in Linkerd.

## Files

| File | What |
|---|---|
| [`00-netpol-istio.yaml`](00-netpol-istio.yaml) | NetworkPolicies so lab 4's default-deny lets the mesh work |
| [`01-istio-install.yaml`](01-istio-install.yaml) | Istio install options: demo profile, Istio CNI, ingress gateway on NodePort 30082 |
| [`02-vote-v2.yaml`](02-vote-v2.yaml) | vote version 2 for the canary |
| [`03-gateway.yaml`](03-gateway.yaml) | Gateway, DestinationRule (v1/v2), VirtualServices: all to v1 |
| [`04-canary-90-10.yaml`](04-canary-90-10.yaml) | 90% v1, 10% v2 |
| [`05-canary-header.yaml`](05-canary-header.yaml) | `x-canary: true` → v2, others 90/10 |
| [`06-promote-v2.yaml`](06-promote-v2.yaml) | 100% v2 |
| [`07-fault-delay-timeout.yaml`](07-fault-delay-timeout.yaml) | injected delay + timeout, injected errors, retries |
| [`08-mtls-strict.yaml`](08-mtls-strict.yaml) | STRICT mTLS for the namespace |
| [`09-mtls-web-permissive.yaml`](09-mtls-web-permissive.yaml) | exception for vote and result (HAProxy is outside the mesh) |
| [`10-authz-deny-mesh-test.yaml`](10-authz-deny-mesh-test.yaml) | AuthorizationPolicy: deny by identity |

---

## 1 · Install Istio

- The `istioctl` CLI and the release files (samples, addons):

```bash
cd ~
curl -L https://istio.io/downloadIstio | ISTIO_VERSION=1.32.2 sh -
export PATH=$HOME/istio-1.32.2/bin:$PATH
echo 'export PATH=$HOME/istio-1.32.2/bin:$PATH' >> ~/.bashrc
istioctl version --remote=false
```

- Is the cluster ready for Istio?

```bash
cd ~/k8s-advanced/6-service-mesh
kubectl config use-context kind-voting
istioctl x precheck
```

- Read [`01-istio-install.yaml`](01-istio-install.yaml), then install:

```bash
istioctl install -f 01-istio-install.yaml -y
kubectl get pods -n istio-system
kubectl get svc istio-ingressgateway -n istio-system
```

- `istiod` (control plane), `istio-ingressgateway` (an Envoy at the edge, NodePort 30082 = localhost:8082), `istio-cni-node` (a DaemonSet that adds Istio's step to the CNI chain of lab 3):

```bash
docker exec voting-worker cat /etc/cni/net.d/10-kindnet.conflist | grep -A3 istio-cni
```

- Istio added its own types (CRDs, lab 5):

```bash
kubectl get crd | grep istio.io | head
```

- Lab 4's default-deny would block the gateway and the metrics scraping. Read [`00-netpol-istio.yaml`](00-netpol-istio.yaml):

```bash
kubectl apply -f 00-netpol-istio.yaml
```

---

## 2 · Before the mesh: traffic is plain text

- worker talks to Redis in clear text. Capture it on Redis's node (lab 3, B6):

```bash
REDIS_NODE=$(kubectl get pod redis-0 -n voting-prod -o jsonpath='{.spec.nodeName}')
kubectl debug node/$REDIS_NODE -it --profile=sysadmin --image=nicolaka/netshoot:v0.13
```

```bash
tcpdump -ni any -A tcp port 6379 -c 30 | grep -a -E "LPOP|RPUSH|votes|voter_id"
```

- In another terminal, vote:

```bash
for i in 1 2 3; do curl -s -X POST -d vote=a http://vote.example.com > /dev/null; done
```

- `RPUSH votes {"voter_id": ..., "vote": "a"}` and `LPOP votes`: anyone on the path can read the ballots. `exit` the debug shell.

---

## 3 · Join the mesh

- Keep the Postgres Pods (managed by the CloudNativePG operator, lab 5) outside the mesh; their operator connects from outside it:

```bash
kubectl patch cluster pg -n voting-prod --type merge -p '{"spec":{"inheritedMetadata":{"annotations":{"sidecar.istio.io/inject":"false"}}}}'
```

- Label the namespace: Istio's webhook (admission, lab 4) adds a sidecar to every **new** Pod:

```bash
kubectl label namespace voting-prod istio-injection=enabled
kubectl get namespace voting-prod --show-labels
```

- Existing Pods do not change. Restart the app:

```bash
kubectl rollout restart deployment/vote deployment/result deployment/worker -n voting-prod
kubectl rollout restart statefulset/redis -n voting-prod
kubectl get pods -n voting-prod -w
```

- Wait for `2/2` on vote, result, worker and redis (Ctrl+C). The Postgres Pods stay `1/1`.
- If Pods are refused by Pod Security, check `kubectl get events -n voting-prod | grep -i forbidden`; with the Istio CNI they should pass `restricted`.
- What was added to a Pod:

```bash
kubectl get pod -n voting-prod -l app=vote -o jsonpath='{.items[0].spec.initContainers[*].name}{" | "}{.items[0].spec.containers[*].name}{"\n"}'
istioctl proxy-status
```

- `istio-proxy` is the sidecar (shown as a native sidecar init container in recent Kubernetes). `proxy-status`: every proxy is connected to istiod and in sync.
- The app still works through HAProxy as before:

```bash
curl -s -o /dev/null -w "vote via HAProxy: %{http_code}\n" http://vote.example.com
```

---

## 4 · After: encrypted, automatically

- Capture the Redis traffic again (the redis Pod may have moved to another node):

```bash
REDIS_NODE=$(kubectl get pod redis-0 -n voting-prod -o jsonpath='{.spec.nodeName}')
kubectl debug node/$REDIS_NODE -it --profile=sysadmin --image=nicolaka/netshoot:v0.13
```

```bash
tcpdump -ni any -A tcp port 6379 -c 30 | grep -a -c -E "LPOP|RPUSH|votes"
```

- Vote again from the other terminal. The count is `0`: no readable ballots on the wire any more. Both sides have sidecars, so they speak **mTLS** by themselves (PERMISSIVE mode). `exit` the debug shell.
- Ask Istio:

```bash
istioctl x describe pod $(kubectl get pod -n voting-prod -l app=worker -o jsonpath='{.items[0].metadata.name}') -n voting-prod
```

- Each workload has an identity certificate from istiod (rotated every 24 hours):

```bash
istioctl proxy-config secret deploy/worker -n voting-prod
```

---

## 5 · The Istio ingress gateway

- Read [`03-gateway.yaml`](03-gateway.yaml):
  - **Gateway**: the ingress gateway accepts `vote.example.com` and `result.example.com` on port 80
  - **DestinationRule** `vote`: two subsets, `v1` and `v2`, by the Pod label `version`
  - **VirtualService** `vote`: all traffic to `v1`; applies at the gateway **and** inside the mesh
  - **VirtualService** `result`: to the result Service

```bash
kubectl apply -f 03-gateway.yaml
kubectl get gateway,virtualservice,destinationrule -n voting-prod
curl -s http://vote.example.com:8082 | grep -o "<title>.*</title>"
curl -s http://result.example.com:8082 | grep -o "<title>.*</title>"
```

- Two front doors now:
  - port 80: HAProxy (lab 1), outside the mesh, goes straight to Pod IPs
  - port 8082: Istio's gateway, inside the mesh: **only this path follows VirtualService rules**
- The routes the gateway's Envoy received:

```bash
istioctl proxy-config routes deploy/istio-ingressgateway -n istio-system
```

---

## 6 · Observability: Prometheus and Kiali

- The addons from the Istio release (lab installs, not production setups):

```bash
kubectl apply -f ~/istio-1.32.2/samples/addons/prometheus.yaml
kubectl apply -f ~/istio-1.32.2/samples/addons/kiali.yaml
kubectl rollout status deploy/prometheus deploy/kiali -n istio-system
```

- Steady traffic through the gateway, in a separate terminal (leave it running):

```bash
while true; do
  curl -s -o /dev/null http://vote.example.com:8082
  curl -s -o /dev/null -X POST -d vote=a http://vote.example.com:8082
  curl -s -o /dev/null http://result.example.com:8082
  sleep 0.5
done
```

- Every sidecar counts every request. Ask Prometheus for vote's request rate:

```bash
kubectl exec -n istio-system deploy/prometheus -c prometheus-server -- wget -qO- 'http://localhost:9090/api/v1/query?query=sum(rate(istio_requests_total{destination_app="vote"}[1m]))by(response_code)'; echo
```

- No code in vote produces this: the sidecar does.
- Open Kiali (istioctl opens a port-forward and the browser; Ctrl+C to stop):

```bash
istioctl dashboard kiali
```

- In Kiali:
  - **Traffic Graph**, namespace `voting-prod`, display **Traffic Animation** and **Security**
  - the app appears by itself: gateway → vote → redis ← worker → db, gateway → result → db
  - lock icons = mTLS; edge labels = request rate, error rate, latency
  - **Applications** / **Workloads**: health, metrics and Envoy logs per service
- Keep Kiali open for the canary.

---

## 7 · Canary release of vote v2

- Read [`02-vote-v2.yaml`](02-vote-v2.yaml): the same vote, labelled `version: v2`, showing "Cats (v2)" / "Dogs (v2)".

```bash
kubectl apply -f 02-vote-v2.yaml
kubectl rollout status deploy/vote-v2 -n voting-prod
kubectl get pods -n voting-prod -l app=vote -L version
```

- The VirtualService still sends 100% to v1, so v2 gets nothing through the gateway (the loop counts which version answered):

```bash
for i in $(seq 1 20); do curl -s http://vote.example.com:8082 | grep -q "(v2)" && echo v2 || echo v1; done | sort | uniq -c
```

- Through HAProxy (outside the mesh, no VirtualService) the Service picks Pods at random: about 1 in 4 (1 v2 Pod of 4):

```bash
for i in $(seq 1 20); do curl -s http://vote.example.com | grep -q "(v2)" && echo v2 || echo v1; done | sort | uniq -c
```

- Without a mesh, traffic share = share of Pods. With a mesh, it is a number you choose.
- **90/10** ([`04-canary-90-10.yaml`](04-canary-90-10.yaml)):

```bash
kubectl apply -f 04-canary-90-10.yaml
for i in $(seq 1 50); do curl -s http://vote.example.com:8082 | grep -q "(v2)" && echo v2 || echo v1; done | sort | uniq -c
```

- About 45 v1 and 5 v2. In Kiali, the vote node splits into v1 and v2 (Versioned app graph) with ~90%/~10% on the edges.
- **Testers first** ([`05-canary-header.yaml`](05-canary-header.yaml)): `x-canary: true` always gets v2:

```bash
kubectl apply -f 05-canary-header.yaml
curl -s -H "x-canary: true" http://vote.example.com:8082 | grep -o "Cats[^<]*"
curl -s http://vote.example.com:8082 | grep -o "Cats[^<]*"
```

- **Promote** ([`06-promote-v2.yaml`](06-promote-v2.yaml)), or **roll back** in one apply:

```bash
kubectl apply -f 06-promote-v2.yaml
for i in $(seq 1 20); do curl -s http://vote.example.com:8082 | grep -q "(v2)" && echo v2 || echo v1; done | sort | uniq -c
kubectl apply -f 03-gateway.yaml
for i in $(seq 1 20); do curl -s http://vote.example.com:8082 | grep -q "(v2)" && echo v2 || echo v1; done | sort | uniq -c
```

- All v2, then all v1 again. No Pods were restarted or scaled: only routing changed.

---

## 8 · Resilience: faults, timeouts, retries

- Read [`07-fault-delay-timeout.yaml`](07-fault-delay-timeout.yaml):
  - `x-test: slow`: the mesh delays the request 3 s; the route's timeout is 1 s → `504`
  - `x-test: broken`: the mesh answers `503` to half of the requests
  - everyone else: normal, with up to 3 retries on errors

```bash
kubectl apply -f 07-fault-delay-timeout.yaml
curl -s -o /dev/null -w "slow:   %{http_code} after %{time_total}s\n" -H "x-test: slow" http://vote.example.com:8082
for i in $(seq 1 10); do curl -s -o /dev/null -w "%{http_code} " -H "x-test: broken" http://vote.example.com:8082; done; echo
curl -s -o /dev/null -w "normal: %{http_code}\n" http://vote.example.com:8082
```

- Test how your callers behave when a dependency is slow or failing, with no code change and only for test traffic. Kiali shows the red share on the edge.
- Back to normal routing:

```bash
kubectl apply -f 03-gateway.yaml
```

---

## 9 · Security: STRICT mTLS and authorization

- Today (PERMISSIVE) a service also accepts plain text. Make the whole namespace **mTLS only** ([`08-mtls-strict.yaml`](08-mtls-strict.yaml)):

```bash
kubectl apply -f 08-mtls-strict.yaml
sleep 5
curl -s -o /dev/null -w "via Istio gateway (in the mesh): %{http_code}\n" http://vote.example.com:8082
curl -s -o /dev/null -w "via HAProxy (outside the mesh): %{http_code}\n" -m 5 http://vote.example.com
```

- The Istio gateway has a sidecar identity: fine. HAProxy has none and sends plain HTTP: **refused** (`503` or a reset). STRICT shuts out everything outside the mesh.
- The fix: a **workload-specific** exception for the two web services ([`09-mtls-web-permissive.yaml`](09-mtls-web-permissive.yaml)). Redis and worker stay STRICT:

```bash
kubectl apply -f 09-mtls-web-permissive.yaml
sleep 5
curl -s -o /dev/null -w "via HAProxy: %{http_code}\n" http://vote.example.com
kubectl get peerauthentication -n voting-prod
```

- **Authorization by identity.** A client inside the mesh, in another namespace:

```bash
kubectl create namespace mesh-test
kubectl label namespace mesh-test istio-injection=enabled
kubectl run client -n mesh-test --image=nicolaka/netshoot:v0.13 -- sleep infinity
kubectl wait --for=condition=Ready pod/client -n mesh-test --timeout=120s
kubectl exec -n mesh-test client -c client -- curl -s -o /dev/null -w "mesh-test -> vote: %{http_code}\n" http://vote.voting-prod
```

- `200`. Its identity, from its certificate: `spiffe://cluster.local/ns/mesh-test/sa/default`.
- Read [`10-authz-deny-mesh-test.yaml`](10-authz-deny-mesh-test.yaml): vote denies anyone from namespace `mesh-test`:

```bash
kubectl apply -f 10-authz-deny-mesh-test.yaml
sleep 5
kubectl exec -n mesh-test client -c client -- curl -s -w "\nHTTP %{http_code}\n" http://vote.voting-prod
curl -s -o /dev/null -w "gateway -> vote: %{http_code}\n" http://vote.example.com:8082
```

- `RBAC: access denied`, `403`, from vote's sidecar. The rule matches a **cryptographic identity**, not an IP: it holds when Pods move or IPs change.
- NetworkPolicy (lab 4) vs AuthorizationPolicy:

| | NetworkPolicy | AuthorizationPolicy |
|---|---|---|
| Enforced by | the CNI, on IPs and ports | the sidecar, on mTLS identity |
| Layer | L3/L4 | L4 and L7 (methods, paths, headers) |
| Needs a mesh | no | yes |

- Use both: defence in depth.

---

## Clean up

- Stop the traffic loop (Ctrl+C) and Kiali. Keep the mesh; remove the test pieces and the v2 canary:

```bash
kubectl delete namespace mesh-test
kubectl delete -f 10-authz-deny-mesh-test.yaml
kubectl delete -f 02-vote-v2.yaml
kubectl get pods -n voting-prod
```

- To leave the mesh entirely later: `kubectl label namespace voting-prod istio-injection-`, restart the workloads, then `istioctl uninstall --purge -y`.

---

## Checkpoint

- Data plane vs control plane: what runs in each, for this app?
- How does traffic get into the sidecar without changing the app?
- Before step 3 you could read the ballots with tcpdump. What changed, and who issued the certificates?
- Why did the VirtualService affect port 8082 but not port 80?
- Without a mesh, what decides the share of traffic each version gets? With Istio?
- What do PERMISSIVE and STRICT accept? Why did HAProxy break under STRICT, and how was it fixed?
- AuthorizationPolicy vs NetworkPolicy: what does each match on?
- Istio vs Linkerd: when would you pick each?
