# Lab 1 · Create a cluster with KinD

Goal: a four-node Kubernetes cluster (one control plane, three workers) on your VM, every part of the architecture found inside it, and a node failure seen from the cluster. No Pods of our own yet: lab 2 builds the images and starts the first workloads.

Builds on: Docker Decks 1–6. Next: [Lab 2 · Create Pods and workloads](../2-create-pod/lab.md).

Time: about 45 minutes.

---

## 0 · What you need (Ubuntu VM)

- An Ubuntu 22.04 or 24.04 VM with at least 4 vCPUs and 8 GB RAM (four KinD nodes; lab 4 runs PostgreSQL and two JVMs), and 20 GB free disk.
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

- Run every command from the folder of the lab you are in (`learner/k8s/labs/1-create-cluster` here), unless the step says otherwise.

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

- Read [`kind.yaml`](kind.yaml): one control plane, three workers, and one published port (127.0.0.1:8443 → NodePort 30080) for lab 5. It is the file from the slide.

```bash
cat kind.yaml
```

- Create the cluster from the file.

```bash
kind create cluster --config kind.yaml
```

- Four nodes. Workers show `ROLES <none>`: they simply carry no role label.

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

- Create a namespace for the payments stack. It stays empty until lab 2.

```bash
kubectl create namespace payments
kubectl get namespaces
```

- Make `payments` the default namespace of this context, so you can drop `-n payments` later.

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

## 7 · Lose a whole node

- First make sure every node is `Ready`.

```bash
kubectl get nodes
```

- Stop the container that is `payments-worker2`: to Kubernetes, the machine has lost power.

```bash
docker stop payments-worker2
```

- Within about a minute the node turns `NotReady`: the kubelet stopped reporting, and the node controller in kube-controller-manager noticed.

```bash
kubectl get nodes -w
```

- The node controller also put two `node.kubernetes.io/unreachable` taints on it: `NoSchedule` (nothing new goes there) and `NoExecute` (Pods there are evicted after their toleration runs out, 5 minutes by default).

```bash
kubectl describe node payments-worker2 | grep -A3 Taints
```

- The system Pods of that node (kube-proxy, kindnet) still show as Running: the API server only knows the last report. In lab 2 (E4) you do this again with notify running and watch its Pods move.

```bash
kubectl get pods -n kube-system -o wide | grep worker2
```

- Bring the node back.

```bash
docker start payments-worker2
```

- It returns to `Ready` and the taints are removed.

```bash
kubectl get nodes
kubectl describe node payments-worker2 | grep -A3 Taints
```

---

## 8 · Keep the cluster

- Keep the `payments` cluster and the `payments` namespace: lab 2 starts from them.
- Only if you ever need to start over:

```bash
kind delete cluster --name payments
kind create cluster --config kind.yaml
kubectl create namespace payments
kubectl config set-context --current --namespace=payments
```

---

## Checkpoint

- Where do the control plane Pods come from, if not from the scheduler?
- Which component noticed that `payments-worker2` was gone, and what did it change on the node?
- Why did the API server still list Running Pods on a stopped node?
- What does `--namespace=payments` in your context change, and what does it not change?
