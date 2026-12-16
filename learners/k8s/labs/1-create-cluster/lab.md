# Lab 1 · Create a cluster with KinD

Goal: a three-node Kubernetes cluster on your laptop, every part of the architecture found inside it, and the first workload healing itself.

Builds on: Docker Decks 1–6. Next: [Lab 2 · Create Pods and workloads](../2-create-pod/lab.md).

Time: about 60 minutes.

---

## 0 · What you need (Ubuntu VM)

- An Ubuntu 22.04 or 24.04 VM with at least 4 vCPUs and 8 GB RAM (lab 4 runs PostgreSQL and two JVMs), and 20 GB free disk.
- Docker Engine (section 0.1) and `kind` and `kubectl` (section 0.2).
- Raised inotify limits and a free port 8443 (section 0.3).

### 0.1 · Install Docker Engine

- Skip this part if `docker version` already shows a Server version.
- Remove old or unofficial Docker packages, if any. "Unable to locate" or "not installed" messages are fine.

```bash
for pkg in docker.io docker-doc docker-compose docker-compose-v2 podman-docker containerd runc; do sudo apt-get remove -y $pkg; done
```

- Install the tools apt needs to fetch Docker's repository over HTTPS.

```bash
sudo apt-get update
sudo apt-get install -y ca-certificates curl
```

- Add Docker's signing key, so apt can check the packages really come from Docker.

```bash
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
```

- Add Docker's apt repository for your Ubuntu release and CPU architecture.

```bash
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo $VERSION_CODENAME) stable" | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null
```

- Install Docker Engine, the CLI, containerd, and the Buildx and Compose plugins.

```bash
sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
```

- Start Docker now and at every boot.

```bash
sudo systemctl enable --now docker
```

- Let your user run docker without sudo: add it to the `docker` group.

```bash
sudo usermod -aG docker $USER
```

- Group changes apply to new logins. Start a shell with the new group (or log out and in).

```bash
newgrp docker
```

- Check it: a Client and a Server version, and the hello-world container runs.

```bash
docker version
docker run --rm hello-world
```

### 0.2 · Install kind and kubectl

- Skip a tool if it is already on your PATH. Commands for an amd64 VM; on an ARM VM use `arm64` in both URLs.

```bash
curl -Lo kind https://kind.sigs.k8s.io/dl/v0.33.0/kind-linux-amd64 && chmod +x kind && sudo mv kind /usr/local/bin/
curl -LO "https://dl.k8s.io/release/$(curl -Ls https://dl.k8s.io/release/stable.txt)/bin/linux/amd64/kubectl" && chmod +x kubectl && sudo mv kubectl /usr/local/bin/
```

### 0.3 · Prepare the VM

- Raise the Linux inotify limits. Without this, a multi-node KinD cluster fails with "too many open files" errors. The second command makes the change permanent.

```bash
sudo sysctl fs.inotify.max_user_watches=524288 fs.inotify.max_user_instances=512
printf 'fs.inotify.max_user_watches=524288\nfs.inotify.max_user_instances=512\n' | sudo tee /etc/sysctl.d/99-kind.conf
```

- Nothing else on the VM may listen on port 8443: the cluster publishes it (lab 5).

```bash
sudo ss -ltnp | grep ':8443' || echo "port free"
```

- The two lab apps are in [`learners/k8s/apps`](../../apps): `notify` (Node) and `payments` (Spring Boot). Both are built inside Docker, so you need no Java or Node on the VM.
- Run every command from the folder of the lab you are in (`learners/k8s/labs/1-create-cluster` here), unless the step says otherwise.

---

## 1 · Check the tools

- KinD needs nothing but Docker: if `docker ps` works, KinD will work.

```bash
docker ps
```

- Print the KinD version.

```bash
kind version
```

- Print the kubectl version. It must be within one minor version of the cluster (older or newer).

```bash
kubectl version --client
```

---

## 2 · A quick one-node cluster

- Create a cluster called `sandbox` with the defaults: one node that is both control plane and worker.
- Watch the steps: node image, node container, control plane, CNI (kindnet), StorageClass.

```bash
kind create cluster --name sandbox
```

- KinD added a context called `kind-sandbox` to `~/.kube/config` and switched to it.

```bash
kubectl config current-context
```

- One node, Ready.

```bash
kubectl get nodes
```

- Where is the API server? A port on 127.0.0.1, published from the node container (Docker Deck 5).

```bash
kubectl cluster-info
```

- To Docker, the whole cluster is one container.

```bash
docker ps --filter name=sandbox
```

- Delete it: the container and the kubeconfig entry go.

```bash
kind delete cluster --name sandbox
```

---

## 3 · The payments cluster, from a file

- Read [`kind.yaml`](kind.yaml): one control plane, two workers, and one published port (127.0.0.1:8443 → NodePort 30080) for lab 5. It is the file from the slide.

```bash
cat kind.yaml
```

- Create the cluster from the file.

```bash
kind create cluster --config kind.yaml
```

- Three nodes. Workers show `ROLES <none>`: they simply carry no role label.

```bash
kubectl get nodes
```

- `-o wide` adds each node's IP (on the Docker network `kind`) and its container runtime (containerd).

```bash
kubectl get nodes -o wide
```

- Docker sees three containers.

```bash
docker ps --format "table {{.Names}}\t{{.Ports}}"
```

- They sit on a user-defined bridge network called `kind` (Docker Deck 5).

```bash
docker network inspect kind --format '{{range .Containers}}{{.Name}} {{.IPv4Address}}{{"\n"}}{{end}}'
```

---

## 4 · kubeconfig and contexts

- The part of kubeconfig for the current context. Certificates are shown as `DATA+OMITTED`.

```bash
kubectl config view --minify
```

- All contexts; the `*` marks the current one.

```bash
kubectl config get-contexts
```

- Make `payments` the default namespace of this context, so you can drop `-n payments` later. (The namespace is created in step 8.)

```bash
kubectl config set-context --current --namespace=payments
```

- Check it: the NAMESPACE column now says payments.

```bash
kubectl config get-contexts
```

---

## 5 · Find the architecture in the cluster

- The cluster's own parts run in `kube-system`. `-o wide` shows the node of each Pod.

```bash
kubectl get pods -n kube-system -o wide
```

- Match them to the architecture:
  - `etcd-…`, `kube-apiserver-…`, `kube-controller-manager-…`, `kube-scheduler-…`: the control plane, on `payments-control-plane`.
  - `coredns-…` ×2: cluster DNS.
  - `kindnet-…` ×3 and `kube-proxy-…` ×3: one per node (they are DaemonSets).

- The control plane Pods are **static Pods**: the kubelet starts them from files on the node.

```bash
docker exec payments-control-plane ls /etc/kubernetes/manifests
```

- Look at one of them: an ordinary Pod manifest.

```bash
docker exec payments-control-plane head -30 /etc/kubernetes/manifests/kube-scheduler.yaml
```

- `crictl` is the `docker ps` of a Kubernetes node. On a worker: only kindnet and kube-proxy so far.

```bash
docker exec payments-worker crictl ps
```

- The kubelet is not a Pod: it is a systemd service on each node.

```bash
docker exec payments-worker systemctl is-active kubelet
```

- The node's own images live in containerd, not in your laptop's Docker.

```bash
docker exec payments-worker crictl images
```

---

## 6 · Explore the API

- Every resource type this cluster serves, with short names, API version, namespaced or not, and kind.

```bash
kubectl api-resources
```

- Only the `apps` group.

```bash
kubectl api-resources --api-group=apps
```

- Only cluster-wide resources.

```bash
kubectl api-resources --namespaced=false
```

- The group/version pairs.

```bash
kubectl api-versions
```

- The built-in manual, from this cluster's own schema.

```bash
kubectl explain deployment.spec
```

- One field, with its type and default.

```bash
kubectl explain deployment.spec.replicas
```

- kubectl is a REST client: `-v=6` prints each request.

```bash
kubectl get nodes -v=6
```

- Call the API directly, no table.

```bash
kubectl get --raw /apis/apps/v1 | head -c 300; echo
```

---

## 7 · Build the lab images and load them into the nodes

- Build notify 1.0 and 1.1 (same code, different version label), from the repository root.

```bash
docker build -t notify:1.0 --build-arg APP_VERSION=1.0 ../../apps/notify
docker build -t notify:1.1 --build-arg APP_VERSION=1.1 ../../apps/notify
```

- Build payments 2.4 and 2.5. The first build downloads Maven dependencies: a few minutes.

```bash
docker build -t payments:2.4 --build-arg APP_VERSION=2.4 ../../apps/payments
docker build -t payments:2.5 --build-arg APP_VERSION=2.5 ../../apps/payments
```

- The nodes cannot see your laptop's images. `kind load` copies them into every node's containerd.

```bash
kind load docker-image notify:1.0 notify:1.1 payments:2.4 payments:2.5 --name payments
```

- Check one node.

```bash
docker exec payments-worker crictl images | grep -E "notify|payments"
```

---

## 8 · First workload: watch it heal

- A namespace for the payments stack.

```bash
kubectl create namespace payments
```

- Three copies of notify, the imperative way (just for today: from lab 2 on, files).

```bash
kubectl create deployment notify --image=notify:1.0 --replicas=3 -n payments
```

- Three Pods spread over the two workers, each with its own Pod IP (10.244.x.x).

```bash
kubectl get pods -n payments -o wide
```

- One command made three kinds of objects: Deployment → ReplicaSet → Pods.

```bash
kubectl get deploy,rs,pods -n payments
```

- Open a second terminal and keep this watch running.

```bash
kubectl get pods -n payments -o wide -w
```

- In the first terminal, delete one Pod (use a real name from the list).

```bash
kubectl delete pod -n payments <one-notify-pod-name>
```

- In the watch: the Pod terminates and a new one with a new name appears within seconds. You deleted a Pod, not the wish for three.

- The story, recorded as events: controller, scheduler, kubelet.

```bash
kubectl get events -n payments --sort-by=.lastTimestamp
```

---

## 9 · Lose a whole node

- Stop the container that is `payments-worker2`: to Kubernetes, the machine has lost power.

```bash
docker stop payments-worker2
```

- Within about a minute the node turns `NotReady`.

```bash
kubectl get nodes -w
```

- Its Pods still show for a while. After about 5 minutes (the default toleration for unreachable nodes) they are replaced on `payments-worker`.

```bash
kubectl get pods -n payments -o wide -w
```

- Bring the node back.

```bash
docker start payments-worker2
```

- It returns to `Ready`. Running Pods are **not** moved back: the scheduler only places new Pods.

```bash
kubectl get nodes
kubectl get pods -n payments -o wide
```

---

## 10 · Keep the cluster

- Keep the `payments` cluster **and** the notify Deployment: in lab 2 you replace this imperative Deployment with a file.
- Only if you ever need to start over:

```bash
kind delete cluster --name payments
kind create cluster --config kind.yaml
kind load docker-image notify:1.0 notify:1.1 payments:2.4 payments:2.5 --name payments
```

---

## Checkpoint

- Which component created the replacement Pod in step 8, and which one chose its node?
- Why did the Pods of the stopped node take about five minutes to be replaced?
- Where do the control plane Pods come from, if not from the scheduler?
- Why did the Pod need `kind load` when `docker images` already listed notify:1.0?
