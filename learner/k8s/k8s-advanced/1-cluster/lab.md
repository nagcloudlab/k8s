# Lab 1 · The cluster and the voting app

One cluster and one app for the whole day. Every later lab builds on this one.

## Concepts

- **KinD** = Kubernetes in Docker: each node is a Docker container
- Our cluster: 1 control plane + 3 workers (worker1, worker2, worker3)
- **CNI** (Container Network Interface) = the plug-in that gives every Pod an IP and connects Pods across nodes
  - without one, nodes stay `NotReady` and Pods cannot start
  - KinD installs its own simple CNI, **kindnet**, by default
  - lab 3 opens it up, and shows why teams choose Calico or Cilium instead
- The app files in [`app/`](app/) are production style:
  - Deployments for stateless services (vote, worker, result)
  - StatefulSets + PVCs for data (redis, db)
  - probes, resource requests, PodDisruptionBudgets, an HPA for vote
  - non-root, read-only filesystem: the namespace enforces Pod Security `restricted`

## Files

| File | What |
|---|---|
| [`kind-config.yaml`](kind-config.yaml) | 4 nodes (1 control plane + 3 workers), default CNI, ports 80/8080/8081/8082 mapped to your machine |
| [`app/00-namespace.yaml`](app/00-namespace.yaml) | namespace `voting-app`, Pod Security `restricted` |
| [`app/01-redis.yaml`](app/01-redis.yaml) | Redis: ConfigMap, 2 Services, StatefulSet |
| [`app/02-db.yaml`](app/02-db.yaml) | Postgres: Secret, 2 Services, StatefulSet |
| [`app/03-vote.yaml`](app/03-vote.yaml) | vote: ConfigMap, Deployment, Service, HPA, PDB |
| [`app/04-worker.yaml`](app/04-worker.yaml) | worker: Deployment, PDB |
| [`app/05-result.yaml`](app/05-result.yaml) | result: Deployment, Service, PDB |
| [`ingress/haproxy-ingress.yaml`](ingress/haproxy-ingress.yaml) | HAProxy Ingress Controller, adapted for the lab (step 4) |
| [`app/06-ingress.yaml`](app/06-ingress.yaml) | Ingress: `vote.example.com` → vote, `result.example.com` → result (step 4) |

---

## 1 · Create the cluster

- Free memory first: delete older lab clusters.

```bash
kind get clusters
kind delete clusters --all
```

- Read [`kind-config.yaml`](kind-config.yaml), then create the cluster:

```bash
cd ~/k8s-advanced/1-cluster
kind create cluster --config kind-config.yaml
kubectl get nodes -L node
```

- KinD names nodes after the cluster (`voting-worker`, `voting-worker2`, `voting-worker3`); the `NODE` column shows our short names worker1–3.
- Nodes start `NotReady` for a few seconds, until the network plug-in is running on them. Watch:

```bash
kubectl get nodes -w
```

- All `Ready`: Ctrl+C.

---

## 2 · The default network plug-in: kindnet

- One `kindnet` Pod per node: a **DaemonSet**. Every CNI runs this way.

```bash
kubectl get daemonset -n kube-system
kubectl get pods -n kube-system -o wide | grep -E "kindnet|coredns"
```

- Each node owns a slice of the Pod network (its **Pod CIDR**). Pods on that node get IPs from it:

```bash
kubectl get nodes -o custom-columns=NODE:.metadata.name,SHORT:.metadata.labels.node,POD_CIDR:.spec.podCIDR
```

- The CNI configuration the kubelet reads on every node:

```bash
docker exec voting-worker ls /etc/cni/net.d/
docker exec voting-worker cat /etc/cni/net.d/10-kindnet.conflist
```

- kindnet is enough to learn on: Pod IPs, routes between nodes, basic NetworkPolicies.
- What it lacks (Calico, Cilium) and how a packet really travels: lab 3.

---

## 3 · Deploy the voting app

- Look at the files: one per service, about 900 lines in total.

```bash
ls app
wc -l app/*.yaml
```

- The namespace first: it carries the Pod Security label.

```bash
cat app/00-namespace.yaml
kubectl apply -f app/00-namespace.yaml
```

- Then the services, data stores first:

```bash
kubectl apply -f app/01-redis.yaml -f app/02-db.yaml
kubectl apply -f app/03-vote.yaml -f app/04-worker.yaml -f app/05-result.yaml
kubectl get pods -n voting-app -w
```

- Wait until every Pod is `1/1 Running` (Ctrl+C). First image pulls take a minute or two.
- worker may restart once or twice while db is still starting: normal, it retries.
- Everything that was created:

```bash
kubectl get deploy,sts,svc,pvc,hpa,pdb -n voting-app
```

- The HPA shows `<unknown>` CPU: there is no metrics-server yet. Lab 2 installs it with Helm.
- Pods are spread over the three workers:

```bash
kubectl get pods -n voting-app -o wide
```

---

## 4 · Ingress: one entry point

- **Ingress** = HTTP routing rules (host, path → Service). One entry point for many apps.
- **Ingress controller** = the proxy that reads those rules and does the routing. Kubernetes has none built in.
- **IngressClass** = which controller handles an Ingress (`ingressClassName: haproxy`).
- We use the **HAProxy Kubernetes Ingress Controller** (HAProxy Technologies), on NodePort 30000 = port 80 of your machine.
- Read [`ingress/haproxy-ingress.yaml`](ingress/haproxy-ingress.yaml), HAProxy's install manifest adapted for the lab:
  - namespace `haproxy-controller`, a ServiceAccount and RBAC: the controller watches Ingresses, Services and Endpoints
  - a ConfigMap with global HAProxy settings
  - the controller Deployment (one HAProxy Pod) and a NodePort Service
  - IngressClass `haproxy`

```bash
kubectl apply -f ingress/haproxy-ingress.yaml
kubectl -n haproxy-controller rollout status deployment/haproxy-kubernetes-ingress --timeout=180s
kubectl -n haproxy-controller get pods,svc
kubectl get ingressclass
```

- Before any rule exists, HAProxy answers every request with `404`:

```bash
curl -s -o /dev/null -w "%{http_code}\n" localhost
```

- Now the rule. Read it, then apply it:

```bash
cat app/06-ingress.yaml
kubectl apply -f app/06-ingress.yaml
kubectl get ingress -n voting-app
```

- Two rules, one controller:
  - `vote.example.com` → Service `vote`
  - `result.example.com` → Service `result` (live totals over WebSocket: HAProxy passes it through)
  - a cookie keeps each browser on one Pod (`haproxy.org/cookie-persistence`)
- The controller routes by the **Host** header. Test with curl:

```bash
curl -s -H "Host: vote.example.com" localhost | grep -o "<title>.*</title>"
curl -s -H "Host: result.example.com" localhost | grep -o "<title>.*</title>"
curl -s -o /dev/null -w "%{http_code}\n" -H "Host: other.example.com" localhost
```

- Each host reaches its own service; an unknown host gets `404` from HAProxy.
- For the browser and plain curl, map both names to your machine once:

```bash
echo "127.0.0.1 vote.example.com result.example.com" | sudo tee -a /etc/hosts
```

- The path of a request: browser → localhost:80 → node port 30000 → HAProxy Pod → a Pod of the Service.

---

## 5 · Vote

- Open two browser tabs:
  - http://vote.example.com: vote
  - http://result.example.com: watch the totals change live
- Without a browser:

```bash
curl -s -X POST -d "vote=a" http://vote.example.com > /dev/null
curl -s -X POST -d "vote=b" http://vote.example.com > /dev/null
```

- Follow one vote through the services:

```bash
kubectl logs -n voting-app deploy/worker --tail=5
kubectl exec -n voting-app redis-0 -- redis-cli llen votes
kubectl exec -n voting-app db-0 -- psql -U postgres -c "select vote, count(*) from votes group by vote;"
```

- Redis list length `0`: the worker already moved the votes to Postgres.
- Several vote Pods share the work. Each page shows which Pod served it ("Processed by container ID").
- curl sends no cookie, so HAProxy spreads its requests over the Pods. Your browser keeps the cookie and stays on one Pod.

```bash
for i in 1 2 3 4 5 6; do curl -s http://vote.example.com | grep -o "container ID [a-z0-9-]*"; done
```

---

## 6 · Data survives a restart

- Delete the db Pod. The StatefulSet recreates `db-0` with the same PVC:

```bash
kubectl delete pod db-0 -n voting-app
kubectl get pods -n voting-app -w
```

```bash
kubectl exec -n voting-app db-0 -- psql -U postgres -c "select count(*) from votes;"
```

- Same count: the votes live on the volume, not in the Pod.

---

## Keep for the next labs

- Keep the cluster and the app running: lab 2 starts from here.

---

## Checkpoint

- Ingress vs Ingress controller: which is the rule, which is the proxy?
- Why were the nodes `NotReady` right after `kind create cluster`?
- Draw the arrows: which service talks to which?
- Which services keep data, and why are they StatefulSets?
- It took seven files and several commands to deploy the app. How would you deploy a second copy with other options, or a production copy with more replicas?
