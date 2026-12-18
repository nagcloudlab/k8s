# Lab 7 · Rancher

Manage the voting cluster, and a second cluster, from one web console: workloads, Helm releases, projects, users and GitOps.

## Concepts

**The problem**
- one cluster: `kubectl` is enough
- ten clusters (dev, UAT, prod, regions, edge sites, clouds): who has access to which? Which version runs where? How do you roll a change to all of them?

**Rancher** (SUSE, open source) = a **multi-cluster management platform**
- one UI and API in front of many clusters, of any kind: EKS, AKS, GKE, RKE2, K3s, OpenShift, KinD...
- **import** existing clusters, or **provision** new ones (RKE2/K3s on VMs, or cloud clusters)
- central **authentication** (AD, LDAP, Entra ID, Okta, GitHub...) and **RBAC** across all clusters
- **Projects**: a Rancher idea: a group of namespaces with shared RBAC, quotas and policies
- **Apps**: Helm charts from catalogs, installed and upgraded from the UI
- **Fleet**: GitOps for many clusters at once
- extras as Helm apps: monitoring (Prometheus + Grafana), logging, Istio, backup, CIS scans, NeuVector security

**How it connects**

```
            browser / kubectl
                   │
            ┌──────▼──────┐  Rancher server (here: a Docker container on the VM)
            │   Rancher   │  UI, API, users, RBAC, Fleet
            └──────▲──────┘
      tunnel out   │   (agents dial Rancher; Rancher never needs to reach the cluster's API)
     ┌─────────────┴──────────────┐
┌────┴────────────┐       ┌───────┴─────────┐
│ cattle-cluster- │       │ cattle-cluster- │
│ agent in voting │       │ agent in edge   │
└─────────────────┘       └─────────────────┘
```

- the **cattle-cluster-agent** inside each cluster opens a WebSocket tunnel **out** to Rancher; Rancher sends API calls back through it
- works through firewalls and NAT: the cluster needs to reach Rancher, not the other way round
- Rancher keeps its own data in a small built-in K3s cluster (its "local" cluster)

**Rancher's place**

| | Rancher | OpenShift | Cloud consoles |
|---|---|---|---|
| Manages | any CNCF cluster, many at once | its own OpenShift clusters | that cloud's clusters |
| Distribution | RKE2, K3s (or none) | OpenShift | EKS, AKS, GKE |
| Cost | open source (SUSE support optional) | subscription | per cluster/hour |

## Files

| File | What |
|---|---|
| [`kind-edge.yaml`](kind-edge.yaml) | a second, one-node cluster ("an edge site") |
| [`fleet-gitrepo.yaml`](fleet-gitrepo.yaml) | Fleet GitRepo: deploy a folder of a Git repository to every cluster |

---

## 1 · Run the Rancher server

- Rancher is heavy (about 2 GB of memory). If the machine is short, remove the Istio addons from lab 6 first:

```bash
kubectl delete -f ~/istio-1.32.2/samples/addons/kiali.yaml -f ~/istio-1.32.2/samples/addons/prometheus.yaml --ignore-not-found
```

- Start Rancher as one container. Notes:
  - `--network kind`: on the same Docker network as the KinD nodes, so the agents can reach it
  - `--privileged`: Rancher runs its own K3s inside
  - `-p 8443:443`: the UI at https://localhost:8443

```bash
docker run -d --name rancher --restart=unless-stopped --privileged --network kind -p 8443:443 rancher/rancher:v2.16.0
docker logs -f rancher 2>&1 | grep -m1 "Bootstrap Password:"
```

- It takes 1–3 minutes to start. Keep the bootstrap password shown.
- The address the agents will use: Rancher's IP on the KinD network:

```bash
RANCHER_IP=$(docker inspect -f '{{(index .NetworkSettings.Networks "kind").IPAddress}}' rancher)
echo "Rancher server URL: https://$RANCHER_IP"
```

---

## 2 · First login

- Open https://localhost:8443 in the VM's browser. Accept the self-signed certificate warning.
- Log in:
  - paste the **bootstrap password**
  - set a new **admin password** (keep it: you need it again in step 6)
  - **Server URL**: enter `https://<RANCHER_IP>` from step 1 (for example `https://172.18.0.6`), not `localhost`. The agents in the clusters connect to this URL; for them `localhost` would be themselves.
  - agree to the terms, **Continue**
- The home page lists one cluster, **local**: Rancher's own built-in K3s. Your clusters come next.

---

## 3 · Import the voting cluster

- In Rancher: **☰ → Cluster Management → Import Existing → Generic**
  - **Cluster Name**: `voting`
  - **Create**
- Rancher shows a registration command. Copy the one that starts with `curl --insecure` (the certificate is self-signed) and run it on the VM, against the voting cluster:

```bash
kubectl config use-context kind-voting
# paste the command from Rancher, it looks like:
# curl --insecure -sfL https://172.18.0.6/v3/import/xxxxxxxx.yaml | kubectl apply -f -
```

- What it created in the cluster:

```bash
kubectl get pods -n cattle-system -w
```

- `cattle-cluster-agent` `1/1 Running` (Ctrl+C). It dials out to Rancher:

```bash
kubectl logs -n cattle-system deploy/cattle-cluster-agent --tail=5
kubectl get deploy -n cattle-system cattle-cluster-agent -o jsonpath='{.spec.template.spec.containers[0].env}' | tr ',' '\n' | grep -A1 CATTLE_SERVER
```

- In Rancher the cluster goes **Pending → Waiting → Active** (1–2 minutes). Rancher may warn that this Kubernetes version is newer than it officially supports: fine for the lab.

---

## 4 · Explore the voting app in Rancher

- **☰ → voting** (the cluster explorer). Top: the namespace filter: pick **voting-prod**.
- Look around; each page is a `kubectl` command you know:

| Rancher page | kubectl |
|---|---|
| **Workloads → Deployments / StatefulSets** | `kubectl get deploy,sts` |
| a Pod → **⋮ → View Logs** | `kubectl logs` |
| a Pod → **⋮ → Execute Shell** | `kubectl exec -it` |
| **Service Discovery → Services / Ingresses** | `kubectl get svc,ingress` |
| **Storage → PersistentVolumeClaims** | `kubectl get pvc` |
| **Policy → Network Policies** | `kubectl get networkpolicy` (lab 4) |
| **More Resources → postgresql.cnpg.io → Clusters** | `kubectl get cluster` (lab 5) |
| **Istio** objects under More Resources | `kubectl get virtualservice` (lab 6) |
| **Apps → Installed Apps** | `helm list -A` (lab 2: the `prod` release) |
| top right **>_** (Kubectl Shell) | `kubectl` in the browser |

- **Scale** worker: Workloads → Deployments → `worker` → **+**. Check it from the terminal:

```bash
kubectl get deploy worker -n voting-prod
```

- Rancher changed the same Deployment you edit with kubectl and Helm: it is a UI on the Kubernetes API, not another layer of objects.
- Scale it back with **−**. (Helm still owns the value; the next `helm upgrade` would reset it: one owner per field, lab 5.)
- **Events** and **Cluster Dashboard**: capacity, Pods per node, recent warnings.

---

## 5 · Projects: group namespaces, share access

- Kubernetes RBAC is per namespace. Rancher adds **Projects**: one project = several namespaces with the same members, quotas and policies.
- **☰ → voting → Cluster → Projects/Namespaces → Create Project**
  - Name: `voting-app`
  - **Create**
- Move the app's namespace into it: on `voting-prod`, **⋮ → Move** → project `voting-app`.
- Behind the scenes it is a label on the namespace:

```bash
kubectl get namespace voting-prod --show-labels | tr ',' '\n' | grep field.cattle.io
```

---

## 6 · Users and RBAC across clusters

- Create a user: **☰ → Users & Authentication → Users → Create**
  - Username `dev2`, a password, Global Permissions: **Standard User**
  - **Create**
- Give dev2 the project, read only: **☰ → voting → Cluster → Projects/Namespaces** → project `voting-app` **⋮ → Edit Config → Add Member**
  - Member: `dev2`, Role: **Read Only**
  - **Save**
- Log in as dev2 in a **private browser window** (https://localhost:8443):
  - only the `voting` cluster is listed, and inside it only the `voting-app` project's namespaces
  - workloads are visible; **Scale**, **Delete** and **Execute Shell** are not offered
- Rancher turned this into ordinary Kubernetes RBAC (lab 4) inside the cluster:

```bash
kubectl get rolebindings -n voting-prod | grep -v "^NAME" | head
```

- In real use, users come from your company directory (Users & Authentication → Auth Provider: Active Directory, Entra ID, Okta...), and one membership grants access on many clusters.
- Close the private window.

---

## 7 · A second cluster, and GitOps with Fleet

- Create a tiny "edge" cluster ([`kind-edge.yaml`](kind-edge.yaml)) and import it like step 3 (Cluster name `edge`):

```bash
kind create cluster --config kind-edge.yaml
kubectl config use-context kind-edge
# paste the curl --insecure ... | kubectl apply -f - command Rancher shows for "edge"
kubectl get pods -n cattle-system -w
```

- Wait until `edge` is **Active** on the home page. Two clusters, one console; dev2 still sees only `voting`.
- **Fleet** = GitOps for many clusters: "what is in this Git folder must run on these clusters"; it watches the repository and applies changes.
- Read [`fleet-gitrepo.yaml`](fleet-gitrepo.yaml): the `simple` folder of Rancher's public examples repository, to **every** cluster.
- **☰ → Continuous Delivery → Git Repos** (workspace `fleet-default`) → **Add Repository**, or **Create from YAML** and paste the file → **Create**.
- Watch it: **Git Repos → simple**: Bundles → Ready, Clusters Ready `2/2`.
- The same app now runs in both clusters, put there by Fleet:

```bash
kubectl --context kind-voting get pods -A | grep -i -E "frontend|redis-" | grep -v voting-prod
kubectl --context kind-edge get pods -A | grep -i -E "frontend|redis-"
```

- Add a third cluster and it gets the app too, with no extra step. Changes to the Git folder roll out to all clusters.
- Remove it from both clusters: **Git Repos → simple → ⋮ → Delete**.

---

## 8 · kubectl through Rancher

- Rancher can hand out a kubeconfig that goes **through** Rancher: one place for access and audit, Rancher's RBAC applies.
- **☰ → voting → top right "Download KubeConfig"** (the file icon). Save it as `~/rancher-voting.yaml`.

```bash
kubectl --kubeconfig ~/rancher-voting.yaml get pods -n voting-prod
grep "server:" ~/rancher-voting.yaml
```

- The server is Rancher (`https://<RANCHER_IP>/k8s/clusters/c-...`), not the cluster's API server. Rancher forwards the call through the agent's tunnel.

---

## Clean up

- Keep the voting cluster. Remove the edge cluster and Rancher:

```bash
kind delete cluster --name edge
kubectl config use-context kind-voting
docker rm -f rancher
rm -f ~/rancher-voting.yaml
```

- The voting cluster still has Rancher's agent, which now has no server to talk to. Remove it:

```bash
kubectl delete namespace cattle-system cattle-fleet-system cattle-impersonation-system --ignore-not-found
```

---

## Checkpoint

- What problem does Rancher solve that `kubectl` does not?
- Which side opens the connection, Rancher or the cluster agent? Why does that matter for clusters behind firewalls?
- Why must the Server URL not be `localhost`?
- What is a Rancher Project, and what does it become inside Kubernetes?
- dev2 got "Read Only" in the UI. What object made that real in the cluster?
- Fleet vs `helm install`: what changes when you have 20 clusters?
