# Lab 5 · Networking with Pods

Goal: follow traffic through the cluster. Covers:
- Pod-to-Pod across nodes
- Services (ClusterIP, NodePort, headless, ExternalName, no selector) and how kube-proxy implements them
- cluster DNS
- readiness and endpoints
- an Ingress controller that brings outside traffic to payments by host and path

Builds on: [Lab 4](../4-storage-with-pod/lab.md) (payments on PostgreSQL, notify, the `notify` Service, the headless `payments-db` Service). Next: [Lab 6 · Security](../6-secure-pod/lab.md).

Time: about 2 hours.

The KinD config from lab 1 (`kind.yaml`) publishes one port on your VM: `127.0.0.1:8443` → NodePort 30080. In this lab it serves two purposes:

| Steps | NodePort 30080 belongs to | So `localhost:8443` reaches |
|---|---|---|
| 7–10 | the payments Service | payments, directly |
| 11–14 | the Traefik Service | the Ingress controller, which routes by host and path |

(Port 8443 carries plain HTTP in this lab; TLS comes in lab 6.)

---

## Before you start

```bash
cd learner/k8s/labs/5-networking-with-pod
kubectl get deploy,sts,svc -n payments
```

- Read [`01-netshoot.yaml`](01-netshoot.yaml): a toolbox Pod with curl, dig, ip, ss and tcpdump. You will run most tests from it.

```bash
kubectl apply -f 01-netshoot.yaml
kubectl wait --for=condition=Ready pod/netshoot --timeout=120s
```

---

## 1 · Every Pod has its own IP

- Pod IPs come from each node's range (`10.244.<node>.0/24`).

```bash
kubectl get pods -o wide
kubectl get nodes -o custom-columns=NAME:.metadata.name,POD-CIDR:.spec.podCIDR
```

- Inside a Pod: one interface `eth0` with the Pod IP, and a default route.

```bash
kubectl exec netshoot -- ip -4 addr show eth0
kubectl exec netshoot -- ip route
```

- Pod to Pod, across nodes, with no NAT and no published ports. Pick a notify Pod on the **other** worker.

```bash
kubectl get pod netshoot -o jsonpath='{.spec.nodeName}{"\n"}'
kubectl get pods -l app=notify -o wide
kubectl exec netshoot -- curl -s <notify-pod-ip-on-the-other-node>:8080/
```

- How it gets there: each node has a route per other node's Pod range (set up by the CNI, kindnet).

```bash
docker exec payments-worker ip route | grep 10.244
```

- Pod IPs are not stable: delete a notify Pod and its replacement has a new IP. This is why Services exist.

```bash
kubectl delete pod $(kubectl get pod -l app=notify -o jsonpath='{.items[0].metadata.name}')
kubectl get pods -l app=notify -o wide
```

---

## 2 · ClusterIP Service: one name, one IP, many Pods

- Read [`02-whoami.yaml`](02-whoami.yaml) (3 Pods that reply with their own name) and [`03-svc-whoami.yaml`](03-svc-whoami.yaml):
  - `port: 8000` is what clients call
  - `targetPort: http` is the container's named port (80)

```bash
kubectl apply -f 02-whoami.yaml -f 03-svc-whoami.yaml
kubectl rollout status deploy/whoami
```

- The Service has a virtual IP from a different range (10.96.x.x) and a port.

```bash
kubectl get svc whoami
```

- Its endpoints: the IPs of the ready Pods that match the selector.

```bash
kubectl get endpointslices -l kubernetes.io/service-name=whoami
kubectl get pods -l app=whoami -o wide
```

- Call it by name, ten times: the Pods take turns (random choice per connection).

```bash
kubectl exec netshoot -- sh -c 'for i in $(seq 10); do curl -s whoami:8000 | grep Hostname; done' | sort | uniq -c
```

- Scale up: the new Pods join the endpoints as soon as they are ready.

```bash
kubectl scale deploy whoami --replicas=5
kubectl get endpointslices -l kubernetes.io/service-name=whoami
```

- The selector is the only link. A Pod with the label joins, whoever created it.

```bash
kubectl run stray --image=traefik/whoami:v1.10 -l app=whoami
kubectl exec netshoot -- sh -c 'for i in $(seq 12); do curl -s whoami:8000 | grep Hostname; done' | sort | uniq -c
kubectl delete pod stray
```

---

## 3 · Readiness decides who gets traffic

- In the second terminal, watch notify's endpoints.

```bash
kubectl get endpointslices -l kubernetes.io/service-name=notify -o wide -w
```

- Make one notify Pod not ready (lab 2's admin switch).

```bash
P=$(kubectl get pod -l app=notify -o jsonpath='{.items[0].metadata.name}')
kubectl exec $P -- wget -qO- --post-data '' localhost:8080/admin/unready
```

- After three failed readiness checks (about 10 s) its IP leaves the endpoints: the Pod is still running, just out of rotation.
- Calls through the Service never reach it.

```bash
kubectl exec netshoot -- sh -c 'for i in $(seq 10); do curl -s notify:8080/ | grep -o "\"pod\":\"[^\"]*\""; done' | sort | uniq -c
```

- Make it ready again: it comes back.

```bash
kubectl exec $P -- wget -qO- --post-data '' localhost:8080/admin/ready
```

---

## 4 · How a Service really works: kube-proxy

- A ClusterIP is not on any interface. No Pod and no node owns `10.96.x.x`.
- kube-proxy, on every node, turns each Service into packet rules. Here: iptables NAT rules.

```bash
docker exec payments-worker iptables -t nat -L KUBE-SERVICES -n | grep whoami
```

- Follow one Service's chain: one rule per endpoint, each chosen with a probability.

```bash
CHAIN=$(docker exec payments-worker iptables -t nat -L KUBE-SERVICES -n | grep "payments/whoami:http cluster IP" | awk '{print $1}')
docker exec payments-worker iptables -t nat -L $CHAIN -n
```

- kube-proxy runs as a DaemonSet in iptables mode.

```bash
kubectl get ds kube-proxy -n kube-system
kubectl get cm kube-proxy -n kube-system -o jsonpath='{.data.config\.conf}' | grep -E "^mode"
```

- A ClusterIP answers only on the Service ports: ping does not work, and that is normal.

```bash
kubectl exec netshoot -- ping -c 1 -W 1 $(kubectl get svc whoami -o jsonpath='{.spec.clusterIP}')
```

---

## 5 · Cluster DNS

- Every Pod's resolver points at the cluster DNS Service (CoreDNS), with search domains for short names.

```bash
kubectl exec netshoot -- cat /etc/resolv.conf
kubectl get svc kube-dns -n kube-system
kubectl get pods -n kube-system -l k8s-app=kube-dns
```

- The full name of a Service: `<service>.<namespace>.svc.cluster.local`.

```bash
kubectl exec netshoot -- dig +short whoami.payments.svc.cluster.local
```

- Short names work thanks to the search list: `whoami`, `whoami.payments`, the full name. (dig needs `+search` to use the list.)

```bash
kubectl exec netshoot -- dig +search +short whoami
kubectl exec netshoot -- dig +search +short whoami.payments
```

- Another namespace needs at least `<service>.<namespace>`.

```bash
kubectl exec netshoot -- dig +search +short kube-dns.kube-system
kubectl exec netshoot -- dig +search +short kube-dns
```

- `ndots:5`: a name with fewer than 5 dots is tried with every search domain first. For outside names, a trailing dot skips that.

```bash
kubectl exec netshoot -- dig +search example.com | grep -E "QUESTION|ANSWER" -A1
```

- Headless Service (`payments-db` from lab 4): DNS returns the **Pod IPs**, not a virtual IP. Each Pod also has its own name.

```bash
kubectl get svc payments-db
kubectl exec netshoot -- dig +short payments-db.payments.svc.cluster.local
kubectl exec netshoot -- dig +short payments-db-0.payments-db.payments.svc.cluster.local
```

- CoreDNS's own config: the `kubernetes` plugin answers cluster names, `forward` sends the rest to the node's resolver.

```bash
kubectl get cm coredns -n kube-system -o jsonpath='{.data.Corefile}'
```

---

## 6 · Ports, named ports and port-forward

- Three numbers to keep apart:
  - `port`: the Service's port
  - `targetPort`: the container's port
  - `nodePort`: the port on every node, only for NodePort Services
- whoami: Service 8000 → container 80.

```bash
kubectl get svc whoami -o jsonpath='{.spec.ports}'; echo
```

- Named target ports keep working if the container port changes; the Service file does not change.
- For a quick look from your VM, port-forward a Service (it picks one Pod).

```bash
kubectl port-forward svc/whoami 9000:8000
```

- In the second terminal:

```bash
curl -s localhost:9000 | head -3
```

- Stop it with Ctrl+C.

---

## 7 · NodePort: payments from outside

- Read [`04-svc-payments-nodeport.yaml`](04-svc-payments-nodeport.yaml): type NodePort, `nodePort: 30080`.

```bash
kubectl apply -f 04-svc-payments-nodeport.yaml
kubectl get svc payments
```

- `PORT(S)` shows `8080:30080/TCP`: inside the cluster 8080, on every node 30080.
- From your VM, through the KinD port mapping 8443 → 30080:

```bash
curl -s localhost:8443/; echo
```

- Make a payment from outside: payments → payments-db and notify, all inside.

```bash
curl -s -X POST localhost:8443/payments -H 'Content-Type: application/json' -d '{"to":"ACC-1001","amount":750}'; echo
curl -s localhost:8443/payments; echo
```

- Any node's IP works on 30080, even a node with no payments Pod.

```bash
for n in payments-control-plane payments-worker payments-worker2 payments-worker3; do IP=$(docker inspect -f '{{.NetworkSettings.Networks.kind.IPAddress}}' $n); echo -n "$n $IP: "; docker exec payments-control-plane curl -s $IP:30080/ | grep -o '"pod":"[^"]*"'; done
```

- `type: LoadBalancer` would ask a cloud for an external load balancer. On KinD it stays `<pending>`; try and see.

```bash
kubectl create service loadbalancer lb-test --tcp=80:80
kubectl get svc lb-test
kubectl delete svc lb-test
```

---

## 8 · ExternalName: a cluster name for an outside host

- Read [`05-svc-external-name.yaml`](05-svc-external-name.yaml): `sms-gateway` is an alias for `example.com`.

```bash
kubectl apply -f 05-svc-external-name.yaml
kubectl get svc sms-gateway
```

- DNS answers with a CNAME: no virtual IP, no proxying.

```bash
kubectl exec netshoot -- dig +search sms-gateway | grep -A2 "ANSWER SECTION"
```

- notify could use `SMS_GATEWAY_URL=http://sms-gateway`. If the vendor changes, only the Service changes.

---

## 9 · A Service without a selector

- Something outside Kubernetes (an old core system) can get a cluster name too:
  - a Service with no selector
  - an EndpointSlice you write yourself
- For the lab, use a whoami Pod's IP as the "legacy" address.

```bash
LIP=$(kubectl get pod -l app=whoami -o jsonpath='{.items[0].status.podIP}'); echo $LIP
```

- Read [`06-svc-no-selector.yaml`](06-svc-no-selector.yaml) and apply it with that IP.

```bash
sed "s/LEGACY_IP/$LIP/" 06-svc-no-selector.yaml | kubectl apply -f -
kubectl get svc legacy-core
kubectl get endpointslices -l kubernetes.io/service-name=legacy-core
```

- Give kube-proxy a few seconds, then call it: always the same Pod, because that is the only address.

```bash
kubectl exec netshoot -- curl -s legacy-core | grep Hostname
```

---

## 10 · Session affinity

- Read [`07-svc-session-affinity.yaml`](07-svc-session-affinity.yaml): the same whoami Pods, `sessionAffinity: ClientIP`.

```bash
kubectl apply -f 07-svc-session-affinity.yaml
kubectl exec netshoot -- sh -c 'for i in $(seq 8); do curl -s whoami-sticky:8000 | grep Hostname; done' | sort | uniq -c
```

- One Pod every time, for this client. Compare with the plain Service.

```bash
kubectl exec netshoot -- sh -c 'for i in $(seq 8); do curl -s whoami:8000 | grep Hostname; done' | sort | uniq -c
```

---

## 11 · An Ingress controller

- An **Ingress** is a set of HTTP routing rules (host, path → Service).
- An **Ingress controller** is the proxy that reads those rules and does the routing. Kubernetes has none built in; we install Traefik.
- Traefik needs NodePort 30080, which payments holds. Read [`08-svc-payments-clusterip.yaml`](08-svc-payments-clusterip.yaml): payments becomes ClusterIP again.

```bash
kubectl apply -f 08-svc-payments-clusterip.yaml
kubectl get svc payments
curl -s -m 3 localhost:8443/ || echo "nothing on 8443 now"
```

- Read [`09-traefik.yaml`](09-traefik.yaml):
  - a namespace and a ServiceAccount
  - RBAC so Traefik may read Ingresses and Services
  - an IngressClass
  - the Deployment
  - a NodePort Service on 30080

```bash
kubectl apply -f 09-traefik.yaml
kubectl rollout status deploy/traefik -n ingress
```

- From the VM, port 8443 now reaches Traefik. No rules yet, so 404.

```bash
curl -s -o /dev/null -w "%{http_code}\n" localhost:8443/
kubectl get ingressclass
```

## 12 · Host-based routing

- Read [`10-ingress-hosts.yaml`](10-ingress-hosts.yaml):
  - `payments.lab.local` → payments
  - `whoami.lab.local` → whoami

```bash
kubectl apply -f 10-ingress-hosts.yaml
kubectl get ingress
```

- The `Host` header decides the backend; one port serves both.

```bash
curl -s -H 'Host: payments.lab.local' localhost:8443/; echo
curl -s -H 'Host: whoami.lab.local' localhost:8443/ | head -3
```

- An unknown host gets 404 from Traefik.

```bash
curl -s -o /dev/null -w "%{http_code}\n" -H 'Host: nobody.lab.local' localhost:8443/
```

- To use the names in a browser on the VM, add them to `/etc/hosts`.

```bash
echo "127.0.0.1 payments.lab.local whoami.lab.local bank.lab.local" | sudo tee -a /etc/hosts
curl -s http://whoami.lab.local:8443/ | head -2
```

- whoami shows the headers Traefik added: `X-Forwarded-For`, `X-Forwarded-Host`, `X-Real-Ip`.

```bash
curl -s http://whoami.lab.local:8443/ | grep -i x-forwarded
```

- Traefik sends traffic straight to the Pod IPs from the endpoints, not through the ClusterIP. Its access log shows each request.

```bash
kubectl logs -n ingress deploy/traefik --tail 3
```

## 13 · Path-based routing

- Read [`11-ingress-paths.yaml`](11-ingress-paths.yaml): on `bank.lab.local`, `/who` → whoami, everything else → payments. The longest matching path wins.

```bash
kubectl apply -f 11-ingress-paths.yaml
curl -s http://bank.lab.local:8443/who/anything | grep -E "Hostname|GET"
curl -s http://bank.lab.local:8443/payments; echo
```

- The full path is passed on unchanged: whoami saw `GET /who/anything`.

## 14 · The whole path of one payment

- Make a payment through the Ingress and follow it:
  - VM:8443
  - NodePort 30080
  - Traefik
  - a payments Pod
  - `payments-db-0.payments-db` (headless) and `notify:8080` (ClusterIP)
  - a notify Pod

```bash
curl -s -X POST http://payments.lab.local:8443/payments -H 'Content-Type: application/json' -d '{"to":"ACC-2002","amount":1200}'; echo
kubectl logs -n ingress deploy/traefik --tail 1
kubectl logs -l app=notify --tail 1 --prefix | grep ACC-2002
kubectl exec payments-db-0 -- psql -U payments -d payments -c "select * from payments order by id desc limit 1;"
```

---

## Clean up

- Keep payments, notify, payments-db, Traefik and the Ingresses: later labs secure and monitor this setup. Remove the demos.

```bash
kubectl delete -f 05-svc-external-name.yaml -f 07-svc-session-affinity.yaml
kubectl delete svc legacy-core
kubectl delete endpointslice legacy-core-1
kubectl scale deploy whoami --replicas=2
```

---

## Checkpoint

- What is in a Service's endpoints, and what removed a notify Pod from them in step 3?
- Which component turns a ClusterIP into a real Pod IP, and where do its rules live?
- Why does `whoami` resolve from the payments namespace but `kube-dns` does not?
- `payments` vs `payments-db`: what does DNS return for each, and why?
- NodePort or Ingress: which one lets many services share one port, and how does it choose?
