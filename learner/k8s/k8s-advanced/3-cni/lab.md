# Lab 3 · Kubernetes networking, deep

How a packet really moves: from a Pod, through a Service, across nodes, out of the cluster. Then the same with Calico and Cilium.

| Part | Topic | Cluster |
|---|---|---|
| A | Linux building blocks, by hand | voting |
| B | Pod networking: CNI, IPAM, veth, routes, tcpdump | voting |
| C | Services: kube-proxy, iptables, conntrack, NodePort | voting |
| D | DNS: CoreDNS, search domains, ndots | voting |
| E | The Ingress path | voting |
| F | Calico: BGP, IP pools, global Deny policy | extra cluster `calico` |
| G | Cilium: eBPF, no kube-proxy, VXLAN, Hubble, L7 policy | extra cluster `cilium` |

## Concepts

**The model: three rules**
- every Pod gets its own IP
- any Pod reaches any Pod, on any node, **without NAT**
- agents on a node (kubelet, system daemons) reach all Pods on that node
- Kubernetes sets the rules; the **CNI plug-in** implements them

**Four kinds of traffic**
- container ↔ container in one Pod: `localhost` (they share one network namespace)
- Pod ↔ Pod: the CNI
- Pod → Service: kube-proxy (or Cilium's eBPF)
- outside → Service: NodePort / LoadBalancer / Ingress

**Linux building blocks** (everything below is made of these)
- **network namespace**: a private network stack: interfaces, routes, iptables. One per Pod.
- **veth pair**: a virtual cable; packets entering one end leave the other. One end in the Pod (`eth0`), one on the node.
- **bridge**: a virtual switch joining many veths (Docker's `docker0`, Flannel's `cni0`)
- **routing table**: where a packet goes next
- **netfilter / iptables**: hooks that filter or rewrite packets (DNAT, SNAT). **conntrack** remembers each rewrite.
- **eBPF**: small programs loaded into the kernel, run on every packet; can replace iptables (Cilium)

**CNI** = a standard: a binary + a JSON config on every node
- Pod created → kubelet → containerd makes the Pod sandbox (pause container + network namespace) → runs the CNI binary with `ADD`
- the binary: creates the veth pair, picks an IP (IPAM), sets routes. Pod deleted → `DEL`
- config: `/etc/cni/net.d/`, binaries: `/opt/cni/bin/`
- the CNI's DaemonSet agent installs these files and programs routes between nodes

**Between nodes**
- **routing**: "node B's Pod range → via node B's IP". Packets keep their Pod IPs. Needs a network that carries Pod IPs (same L2, or BGP with routers).
- **overlay (VXLAN, Geneve, IPIP)**: the Pod packet is wrapped in a UDP packet between node IPs. Works on any network; costs ~50 bytes per packet (smaller MTU) and some CPU.

**Services**
- a Service IP is **virtual**: **a virtual IP plus a translation rule**, never a real endpoint; no interface has it (except IPVS mode's dummy `kube-ipvs0`), nothing answers ARP or ping for it
- kube-proxy watches Services and EndpointSlices and writes rules on **every node**: "Service IP:port → DNAT to one Pod IP:port"
- modes: `iptables` (default), `ipvs` (deprecated), `nftables` (newer); or none: Cilium does it in eBPF
- the rewrite happens on the **client's** node, before routing. The network only ever sees Pod IPs.

**DNS**: CoreDNS gives every Service a name: `<service>.<namespace>.svc.cluster.local`.

## Why choose another CNI

| | kindnet | Flannel | Calico | Cilium |
|---|---|---|---|---|
| Made for | KinD, learning | simple clusters | production, any size | production, any size |
| Between nodes | routes | VXLAN overlay | BGP routes, VXLAN or IPIP | VXLAN/Geneve or native routes |
| Data plane | iptables | iptables | iptables, nftables or eBPF | eBPF |
| Kubernetes NetworkPolicy | basic | no | yes | yes |
| Own policies | no | no | global, ordered, **Deny**, host endpoints | global, **L7** (HTTP, gRPC, Kafka), DNS names |
| Replaces kube-proxy | no | no | yes (eBPF mode) | yes |
| Traffic visibility | no | no | flow logs (Whisker) | **Hubble**: flows, map, L7 |
| Encryption | no | no | WireGuard | WireGuard, IPsec |
| BGP to data-centre routers | no | no | **yes** (its core) | yes |

- **Calico**: the long-time standard; strongest policy model; BGP fits data centres with physical routers; many enterprise installs.
- **Cilium**: eBPF instead of long iptables chains; identity-based and L7-aware policies; Hubble; can replace kube-proxy. Used by GKE Dataplane V2 and AKS "powered by Cilium".
- Cloud CNIs (AWS VPC CNI, Azure CNI): Pods get IPs straight from the cloud network, no overlay.
- Pick by: policy needs (Deny? L7?), network (routers with BGP? overlay needed?), scale (thousands of Services → eBPF), visibility, team skills, what your platform (OpenShift, Rancher, cloud) supports.

## Files

| File | What |
|---|---|
| [`netlab.yaml`](netlab.yaml) | privileged toolbox Pod (netshoot) on voting-worker |
| [`vote-nodeport.yaml`](vote-nodeport.yaml) | a NodePort Service for the prod vote Pods (port 30080 = localhost:8080) |
| [`kind-calico.yaml`](kind-calico.yaml) | extra cluster, no CNI, Pod range 192.168.0.0/16 |
| [`calico-deny-default-ns.yaml`](calico-deny-default-ns.yaml) | Calico GlobalNetworkPolicy with Deny |
| [`kind-cilium.yaml`](kind-cilium.yaml) | extra cluster, no CNI, **no kube-proxy** |
| [`cilium-vote-l7.yaml`](cilium-vote-l7.yaml) | CiliumNetworkPolicy at HTTP level |

---

# Part A · Linux building blocks, by hand

Build what a CNI and kube-proxy build, with plain Linux commands, inside one privileged Pod.

## A1 · The toolbox Pod

```bash
cd ~/k8s-advanced/3-cni
kubectl config use-context kind-voting
kubectl apply -f netlab.yaml
kubectl wait --for=condition=Ready pod/netlab --timeout=120s
kubectl exec -it netlab -- bash
```

- Everything in part A runs **inside** this shell.

## A2 · Two "Pods" = two network namespaces

```bash
ip netns add red
ip netns add blue
ip netns list
ip netns exec red ip link
```

- `red` has only `lo`, and it is down: an empty network stack, like a new Pod before the CNI runs.
- You may also see `tunl0`, `gre0`, `sit0`, `ip6tnl0` ... (`@NONE`, `DOWN`): the kernel adds these placeholder tunnel devices to every namespace when tunnel modules are loaded on the machine. Unused; ignore them.
- No `eth0`, no IP, no route: this "Pod" cannot talk to anyone yet.

## A3 · Cables (veth) and a switch (bridge)

- One bridge `br0` = the node's virtual switch. One veth pair per namespace: one end inside, one end on the bridge.

```bash
ip link add br0 type bridge
ip link set br0 up
ip addr add 10.99.0.1/24 dev br0

ip link add veth-red type veth peer name red-eth0
ip link set red-eth0 netns red
ip link set veth-red master br0 up

ip link add veth-blue type veth peer name blue-eth0
ip link set blue-eth0 netns blue
ip link set veth-blue master br0 up
```

- Inside each namespace: rename to `eth0`, give an IP (this is **IPAM**), bring it up, default route via the bridge:

```bash
ip netns exec red  ip link set red-eth0 name eth0
ip netns exec red  ip addr add 10.99.0.2/24 dev eth0
ip netns exec red  ip link set eth0 up
ip netns exec red  ip link set lo up
ip netns exec red  ip route add default via 10.99.0.1

ip netns exec blue ip link set blue-eth0 name eth0
ip netns exec blue ip addr add 10.99.0.3/24 dev eth0
ip netns exec blue ip link set eth0 up
ip netns exec blue ip link set lo up
ip netns exec blue ip route add default via 10.99.0.1
```

```bash
ip netns exec red ping -c 2 10.99.0.3
ip netns exec red ip route
bridge link
```

- Two "Pods" talk through veth → bridge → veth. A bridge-based CNI (Flannel, Docker) runs exactly these steps on `ADD`.

## A4 · A "Service" = a virtual IP + DNAT

- A web server in `blue`:

```bash
ip netns exec blue socat TCP-LISTEN:80,fork,reuseaddr SYSTEM:'echo "HTTP/1.0 200 OK"; echo; echo hello from blue' &
ip netns exec red curl -s 10.99.0.3
```

- Now a "Service IP" 10.99.100.100 that exists on no interface:

```bash
ip netns exec red curl -s -m 2 10.99.100.100 || echo "nobody has 10.99.100.100"
```

- One iptables rule in red's namespace: "traffic to 10.99.100.100:80 → rewrite the destination to 10.99.0.3:80". This is what kube-proxy writes for every Service.

```bash
ip netns exec red iptables -t nat -A OUTPUT -d 10.99.100.100 -p tcp --dport 80 -j DNAT --to-destination 10.99.0.3:80
ip netns exec red curl -s 10.99.100.100
ip netns exec red conntrack -L 2>/dev/null | grep 10.99.100.100
```

- conntrack shows both views of one connection: sent to `10.99.100.100`, really answered by `10.99.0.3`. Replies are rewritten back automatically.

## A5 · Clean up part A

```bash
kill %1
ip netns del red
ip netns del blue
ip link del br0
exit
```

## A6 · What part A showed

| Step | Idea | In Kubernetes |
|---|---|---|
| A2 | **A Pod is a network namespace**: its own interfaces, IPs, routes and iptables; empty at first | containerd creates it (held by the pause container) |
| A3 | **Connecting it is the CNI's job**: veth pair (`eth0` in the Pod, other end on the node), bridge or routes, an IP (IPAM), a default route | the CNI plug-in, on `ADD` |
| A4 | **A Service IP is on no interface**: it is a destination that a NAT rule rewrites (DNAT) to a Pod IP; conntrack rewrites the replies back | kube-proxy, on every node |

- **A Pod is a network namespace; the CNI wires it with veth, routes and an IP; a Service is not an interface but a virtual IP plus a translation rule.**
- **A Service never answers by itself**: something on the client's node always translates it to a Pod IP first.
- **The translation happens on the client's node, before routing**: the network only ever sees Pod IPs (part C3 proves it).
- **You cannot ping a ClusterIP**: the rules match the Service's TCP/UDP ports only, and no interface owns the IP to answer ICMP.
- **How the translation is done depends on the mode:**
  - kube-proxy `iptables` (default, this lab): iptables DNAT rules
  - kube-proxy `nftables`: the same, as nftables rules
  - kube-proxy `ipvs`: the exception: Service IPs are added to a dummy interface `kube-ipvs0` so the kernel accepts the packets, then IPVS balances them; still nothing listens on them
  - Cilium (part G): an entry in an **eBPF map**, no iptables at all

---

# Part B · Pod networking on the voting cluster

## B1 · The CNI files on every node

```bash
kubectl get daemonset -n kube-system
docker exec voting-worker ls /etc/cni/net.d/
docker exec voting-worker cat /etc/cni/net.d/10-kindnet.conflist
docker exec voting-worker ls /opt/cni/bin/
```

- kindnet's config:
  - `ptp`: point-to-point: one veth per Pod, **no bridge**; the node routes to each Pod directly
  - `host-local` IPAM, range = this node's Pod CIDR
  - `portmap`: support for `hostPort`

## B2 · IPAM: each node owns a slice

```bash
kubectl get nodes -o custom-columns=NODE:.metadata.name,SHORT:.metadata.labels.node,POD_CIDR:.spec.podCIDR
kubectl get pods -n voting-prod -o wide
```

- Every Pod IP sits inside its node's Pod CIDR. The control plane (controller-manager) hands out the slices; the CNI's IPAM hands out IPs within them.

## B3 · The Pod sandbox

- Every Pod has a hidden **pause** container that holds the network namespace; app containers join it. That is why containers in one Pod share `localhost`.

```bash
docker exec voting-worker crictl pods --namespace voting-prod
docker exec voting-worker crictl ps --namespace voting-prod
```

## B4 · One Pod, one veth pair

```bash
POD=$(kubectl get pod -n voting-prod -l app=vote -o jsonpath='{.items[0].metadata.name}')
NODE=$(kubectl get pod -n voting-prod $POD -o jsonpath='{.spec.nodeName}')
POD_IP=$(kubectl get pod -n voting-prod $POD -o jsonpath='{.status.podIP}')
echo "$POD  $POD_IP  on $NODE"
```

- Inside the Pod, `eth0` points to its partner's interface number (`iflink`):

```bash
kubectl exec -n voting-prod $POD -- cat /sys/class/net/eth0/iflink
```

- On the node, that number is a `veth...`; and the node has a route "this Pod IP → that veth":

```bash
docker exec $NODE ip -o link | grep veth
docker exec $NODE ip route | grep $POD_IP
```

## B5 · Routes to other nodes

```bash
docker exec voting-worker ip route
kubectl get nodes -o wide
```

- One line per other node: "its Pod CIDR via its node IP". No tunnel device: kindnet only writes routes.

## B6 · Watch packets: tcpdump on a node

- Where do worker, result and db run?

```bash
kubectl get pods -n voting-prod -o wide | grep -E "^(worker|result|db)"
```

- Every Postgres connection ends at `db-0`'s node, so capture there. result queries Postgres every second: there is always traffic.

```bash
DB_NODE=$(kubectl get pod db-0 -n voting-prod -o jsonpath='{.spec.nodeName}')
echo $DB_NODE
```

- `kubectl debug node/...` starts a Pod in that node's own network namespace, with tools:

```bash
kubectl debug node/$DB_NODE -it --profile=sysadmin --image=nicolaka/netshoot:v0.13
```

- Inside the debug shell: all Postgres traffic on this node, on every interface:

```bash
tcpdump -ni any tcp port 5432 -c 20
```

- Read the lines:
  - interface `eth0` In: arriving from another node; `veth...` Out: handed to db's cable
  - source and destination are **Pod IPs** (10.244.x.x), even on `eth0`: **no NAT, no encapsulation between nodes**
  - the source IPs are result's and worker's Pods (compare with the list above)
- Vote a few times from another terminal and watch worker's packets join in:

```bash
for i in 1 2 3 4 5; do curl -s -X POST -d vote=a http://vote.example.com > /dev/null; done
```

- Packet path, result on node 1 → db on node 2:

```
result eth0 → veth → node1 routing table → node1 eth0 → [Docker network] → node2 eth0 → node2 routing table → veth → db eth0
```

- If result or worker runs on the same node as db, its packets show only `veth` lines: same-node traffic never touches `eth0`.
- Leave the debug shell with `exit`.

---

# Part C · Services and kube-proxy

## C1 · A Service is a name, an IP and a list of endpoints

```bash
kubectl get svc -n voting-prod
kubectl get endpointslices -n voting-prod -l kubernetes.io/service-name=vote
kubectl get pods -n voting-prod -l app=vote -o wide
```

- The EndpointSlice lists the Pod IPs behind the Service (only **Ready** Pods). Service CIDR: 10.96.0.0/16; Pod CIDR: 10.244.0.0/16.
- **A ClusterIP answers on its ports, never to ping:**

```bash
VOTE_IP=$(kubectl get svc vote -n voting-prod -o jsonpath='{.spec.clusterIP}')
kubectl exec netlab -- ping -c 2 -W 2 $VOTE_IP || echo "no answer to ping: no interface owns $VOTE_IP"
kubectl exec netlab -- curl -s -o /dev/null -w "port 80: HTTP %{http_code}\n" http://$VOTE_IP
```
- kube-proxy: one Pod per node, watching Services and EndpointSlices:

```bash
kubectl get pods -n kube-system -l k8s-app=kube-proxy -o wide
kubectl get configmap kube-proxy -n kube-system -o yaml | grep "mode:"
```

- `mode: ""` or `iptables`: the steps below. (`nftables`: same idea, see `nft list ruleset`.)

## C2 · Walk the iptables chains

- Open the node debug shell again:

```bash
kubectl debug node/voting-worker -it --profile=sysadmin --image=nicolaka/netshoot:v0.13
```

- Inside: the entry chain, one line per Service port:

```bash
iptables -t nat -L KUBE-SERVICES -n | grep voting-prod
```

- Follow the vote Service's chain (copy its `KUBE-SVC-...` name):

```bash
SVC=$(iptables -t nat -L KUBE-SERVICES -n | grep "voting-prod/vote:http cluster IP" | awk '{print $1}')
iptables -t nat -L $SVC -n
```

- One `KUBE-SEP-...` per Pod, chosen with `statistic mode random probability`: 1/3, then 1/2 of the rest, then the last. Equal share, no real load balancing.
- One endpoint chain = one DNAT to a Pod IP:port:

```bash
SEP=$(iptables -t nat -L $SVC -n | grep KUBE-SEP | head -1 | awk '{print $1}')
iptables -t nat -L $SEP -n
```

- `DNAT ... to:10.244.x.x:8080`: Service port 80 becomes the Pod's port 8080 here, on the client's node.
- How big does this get?

```bash
iptables-save -t nat | grep -c "^-A KUBE"
```

- Every Service and every endpoint adds rules, on every node. Thousands of Services → long chains and slow updates: why big clusters move to eBPF (part G).
- Leave the shell open for C3.

## C3 · conntrack: the rewrite, remembered

- In another terminal: call the vote Service from netlab (it runs on voting-worker):

```bash
kubectl exec netlab -- curl -s -o /dev/null -w "%{http_code}\n" http://vote.voting-prod
```

- In the debug shell:

```bash
VIP=$(iptables -t nat -L KUBE-SERVICES -n | grep "voting-prod/vote:http cluster IP" | awk '{print $5}')
echo $VIP
conntrack -L -d $VIP 2>/dev/null
```

- One line, two halves: the packet went **to the Service IP**, the reply came **from a Pod IP**. conntrack rewrites every reply back so the client never notices.
- `exit` the debug shell.

## C4 · Scale, and the rules follow

- Change result's replicas through Helm (values from lab 2):

```bash
helm upgrade prod ~/k8s-advanced/2-helm/charts/environments/prod -n voting-prod --reuse-values --set result.replicas=3
kubectl get endpointslices -n voting-prod -l kubernetes.io/service-name=result
```

```bash
docker exec voting-worker sh -c 'iptables -t nat -L $(iptables -t nat -L KUBE-SERVICES -n | grep "voting-prod/result:http cluster IP" | awk "{print \$1}") -n'
```

- Three endpoint chains now. kube-proxy rewrote the rules on every node within a second or two.

```bash
helm upgrade prod ~/k8s-advanced/2-helm/charts/environments/prod -n voting-prod --reuse-values --set result.replicas=2
```

## C5 · NodePort and externalTrafficPolicy

- Read [`vote-nodeport.yaml`](vote-nodeport.yaml): the vote Pods, also on port 30080 of **every** node.

```bash
kubectl apply -f vote-nodeport.yaml
kubectl get svc vote-np -n voting-prod
curl -s localhost:8080 | grep -o "<title>.*</title>"
```

- Path: your machine :8080 → control-plane node :30080 → kube-proxy DNAT → a vote Pod on **some worker**.
- The control plane runs no vote Pod, so the packet hops to another node. On that hop kube-proxy also **SNATs**: the Pod sees the node's IP, not yours. Check the client IP in vote's access log:

```bash
curl -s localhost:8080 > /dev/null
kubectl logs -n voting-prod -l app=vote --tail=1 --prefix | grep "GET /"
```

- Switch to `externalTrafficPolicy: Local`: only nodes that **have** a vote Pod answer, with no extra hop and no SNAT.

```bash
kubectl patch svc vote-np -n voting-prod -p '{"spec":{"externalTrafficPolicy":"Local"}}'
curl -s -m 3 localhost:8080 > /dev/null && echo answered || echo "control plane: no vote Pod here, no answer"
```

- Call a worker that has a vote Pod, directly on its node IP (works from a Linux VM, which reaches the Docker network):

```bash
WORKER=$(kubectl get pod -n voting-prod -l app=vote -o jsonpath='{.items[0].spec.nodeName}')
WORKER_IP=$(kubectl get node $WORKER -o jsonpath='{.status.addresses[0].address}')
curl -s $WORKER_IP:30080 > /dev/null
kubectl logs -n voting-prod -l app=vote --tail=1 --prefix | grep "GET /"
```

- Now the log shows **your** address (the Docker gateway, 172.18.0.1): the real client IP is kept.

| externalTrafficPolicy | Who answers | Client IP seen by the Pod | Extra hop |
|---|---|---|---|
| Cluster (default) | every node | a node IP (SNAT) | possible |
| Local | only nodes with a Pod | the real client | never |

- Cloud load balancers use health checks to send traffic only to nodes that answer with `Local`.

```bash
kubectl delete -f vote-nodeport.yaml
```

## C6 · Session affinity

- `sessionAffinity: ClientIP` makes kube-proxy send one client to the same Pod every time (an extra `recent` match in iptables). Off by default: each new connection picks a Pod at random.

---

# Part D · DNS

## D1 · CoreDNS

```bash
kubectl get deploy,svc -n kube-system -l k8s-app=kube-dns
kubectl get configmap coredns -n kube-system -o yaml | sed -n '/Corefile/,/^kind/p'
```

- `kubernetes cluster.local ...`: answer names of Services and Pods from the API.
- `forward . /etc/resolv.conf`: everything else goes to the node's upstream DNS.
- `cache 30`: answers cached 30 seconds.

## D2 · A Pod's resolv.conf

```bash
kubectl exec -n voting-prod deploy/result -- cat /etc/resolv.conf
```

- `nameserver 10.96.0.10`: the kube-dns Service IP (kube-proxy sends it to a CoreDNS Pod).
- `search voting-prod.svc.cluster.local svc.cluster.local cluster.local`: why `db` alone works from inside the namespace.
- `options ndots:5`: a name with fewer than 5 dots tries every search domain **first**.

## D3 · Short names, long names, other namespaces

```bash
kubectl exec netlab -- cat /etc/resolv.conf
kubectl exec netlab -- dig +short +search vote
kubectl exec netlab -- dig +short +search vote.voting-prod
kubectl exec netlab -- dig +short vote.voting-prod.svc.cluster.local
```

- `vote` alone fails from namespace `default` (searched as `vote.default.svc.cluster.local`). Add the namespace, or use the full name.

## D4 · The ndots trap

- An external name with fewer than 5 dots is first tried with every search domain:

```bash
kubectl exec netlab -- dig +search +showsearch example.com | grep -E "^;; QUESTION|IN\s+A$|NXDOMAIN|status"
```

- Several failed lookups before the real one: extra latency and DNS load in busy apps.
- Fixes: a trailing dot (`example.com.`), or `dnsConfig: options: [{name: ndots, value: "2"}]` in the Pod spec.

## D5 · Headless Services: DNS returns Pods

- `db-headless` has `clusterIP: None`: no virtual IP, no kube-proxy rules. DNS answers with the Pod IPs themselves (used by StatefulSets):

```bash
kubectl get svc db db-headless -n voting-prod
kubectl exec netlab -- dig +short db.voting-prod.svc.cluster.local
kubectl exec netlab -- dig +short db-headless.voting-prod.svc.cluster.local
kubectl exec netlab -- dig +short db-0.db-headless.voting-prod.svc.cluster.local
kubectl get pod db-0 -n voting-prod -o wide
```

- `db` → a Service IP (10.96.x.x); `db-headless` and `db-0.db-headless` → the Pod IP (10.244.x.x).
- A stable name per Pod (`db-0.db-headless`): how replicas of a database find each other.

---

# Part E · The Ingress path

- HAProxy (lab 1) does **not** use the Service IP. It reads the EndpointSlices and sends straight to Pod IPs:

```bash
kubectl get endpointslices -n voting-prod -l kubernetes.io/service-name=vote -o jsonpath='{.items[*].endpoints[*].addresses}'; echo
kubectl exec -n haproxy-controller deploy/haproxy-kubernetes-ingress -- grep -A12 "voting-prod_svc_vote" /etc/haproxy/haproxy.cfg | grep -E "backend|server"
```

- The `server` lines carry the Pod IPs. Full path for http://vote.example.com:

```
browser → your machine :80 → control-plane :30000 (NodePort, kube-proxy DNAT) → HAProxy Pod
        → HAProxy picks a vote Pod IP (cookie) → routed across nodes (part B) → vote Pod :8080
```

---

# Part F · Calico

- Three clusters at once is heavy. If memory is short, pause the voting cluster (it starts again in G7):

```bash
docker stop voting-control-plane voting-worker voting-worker2 voting-worker3
```

## F1 · A cluster without a CNI

```bash
kind create cluster --config kind-calico.yaml
kubectl get nodes
docker exec calico-worker ls /etc/cni/net.d/
```

- `NotReady`, and the CNI config folder is empty.

## F2 · Install Calico with its operator

- The **Tigera operator** installs and manages Calico from one `Installation` object (operators: lab 5).

```bash
CALICO_VERSION=$(curl -s https://api.github.com/repos/projectcalico/calico/releases/latest | grep '"tag_name"' | cut -d'"' -f4)
echo $CALICO_VERSION
kubectl create -f https://raw.githubusercontent.com/projectcalico/calico/$CALICO_VERSION/manifests/tigera-operator.yaml
kubectl create -f https://raw.githubusercontent.com/projectcalico/calico/$CALICO_VERSION/manifests/custom-resources.yaml
kubectl get tigerastatus -w
```

- Wait until `calico` and `apiserver` are `AVAILABLE True` (2–3 minutes), Ctrl+C.

```bash
kubectl get nodes
kubectl get pods -n calico-system -o wide
docker exec calico-worker cat /etc/cni/net.d/10-calico.conflist | head -30
```

- `calico-node` on every node: Felix (programs routes and iptables) + BIRD (the BGP daemon). `calico-typha`: fans out API updates. `calico-kube-controllers`.

## F3 · IP pools, blocks, BGP

- Calico IPAM: one **IPPool**, cut into **blocks** (/26 = 64 IPs) handed to nodes on demand. More flexible than a fixed Pod CIDR per node.

```bash
kubectl get installation default -o jsonpath='{.spec.calicoNetwork}'; echo
kubectl get ippools.projectcalico.org -o yaml | grep -E "cidr|blockSize|encapsulation|vxlanMode|ipipMode|natOutgoing"
kubectl get blockaffinities.projectcalico.org
```

- Nodes exchange their blocks with **BGP**, like real routers. The BGP sessions from one node:

```bash
kubectl exec -n calico-system ds/calico-node -c calico-node -- birdcl -s /var/run/calico/bird.ctl show protocols
```

- `Established` = a BGP peer (the other nodes, full mesh). In a data centre, Calico can peer with the top-of-rack routers so Pod IPs are routable from outside the cluster.
- The result, as routes:

```bash
docker exec calico-worker ip route
```

- `proto bird` = learned over BGP; `blackhole` = this node's own block; `cali...` = one per local Pod; `vxlan.calico` = encapsulated route (used only across subnets with `VXLANCrossSubnet`).

## F4 · The voting app on Calico

- The same UAT chart from lab 2. No Ingress controller here, so the Ingress object just sits unused.
- The chart's dependencies were fetched in lab 2; if Helm says one is missing, rerun lab 2's `helm dependency update` commands.

```bash
kubectl create namespace voting-uat
kubectl label namespace voting-uat pod-security.kubernetes.io/enforce=restricted
helm install uat ~/k8s-advanced/2-helm/charts/environments/uat -n voting-uat
kubectl get pods -n voting-uat -o wide -w
```

- All `1/1 Running`: Ctrl+C. IPs from 192.168.x.x, in each node's block.
- Felix's iptables chains (`cali-...`) on a node, next to kube-proxy's (`KUBE-...`):

```bash
docker exec calico-worker sh -c 'iptables-save | grep -c "^-A cali-"; iptables-save | grep -c "^-A KUBE-"'
```

- A client Pod in `default`:

```bash
kubectl run client --image=busybox:1.36 --restart=Never -- sleep 3600
kubectl wait --for=condition=Ready pod/client --timeout=60s
kubectl exec client -- wget -qO- -T 3 http://vote.voting-uat | grep -o "<title>.*</title>"
```

## F5 · A policy Kubernetes cannot express

- Read [`calico-deny-default-ns.yaml`](calico-deny-default-ns.yaml):
  - **global**: no namespace; protects every voting-app Pod in the cluster
  - **Deny**: Kubernetes NetworkPolicies can only allow
  - **order**: lower is checked first, so a platform team's rules win over app teams'

```bash
kubectl apply -f calico-deny-default-ns.yaml
kubectl get globalnetworkpolicies.projectcalico.org
kubectl exec client -- wget -qO- -T 3 http://vote.voting-uat || echo "client in default: DENIED"
kubectl exec -n voting-uat deploy/result -- node -e "require('net').connect(5432,'db',()=>{console.log('result -> db still OK');process.exit()})"
```

```bash
kubectl delete -f calico-deny-default-ns.yaml
kubectl exec client -- wget -qO- -T 3 http://vote.voting-uat | grep -o "<title>.*</title>"
```

## F6 · Clean up part F

```bash
kind delete cluster --name calico
```

---

# Part G · Cilium: eBPF and no kube-proxy

## G1 · Cilium CLI and a cluster with no CNI and no kube-proxy

```bash
CILIUM_CLI_VERSION=$(curl -s https://raw.githubusercontent.com/cilium/cilium-cli/main/stable.txt)
curl -L --fail --remote-name-all https://github.com/cilium/cilium-cli/releases/download/${CILIUM_CLI_VERSION}/cilium-linux-amd64.tar.gz{,.sha256sum}
sha256sum --check cilium-linux-amd64.tar.gz.sha256sum
sudo tar xzvfC cilium-linux-amd64.tar.gz /usr/local/bin
rm cilium-linux-amd64.tar.gz{,.sha256sum}
cilium version --client
```

- Read [`kind-cilium.yaml`](kind-cilium.yaml): `kubeProxyMode: none`.

```bash
kind create cluster --config kind-cilium.yaml
kubectl get daemonset -n kube-system
```

- No `kube-proxy` DaemonSet at all.

## G2 · Install Cilium as the kube-proxy replacement

- Without kube-proxy, nothing translates the `kubernetes` Service IP yet, so Cilium is told the API server's real address:

```bash
cilium install --set kubeProxyReplacement=true --set k8sServiceHost=cilium-control-plane --set k8sServicePort=6443
cilium status --wait
cilium hubble enable --ui
cilium status --wait
kubectl get pods -n kube-system -o wide | grep -E "cilium|hubble"
```

```bash
kubectl exec -n kube-system ds/cilium -c cilium-agent -- cilium-dbg status | grep -E "KubeProxyReplacement|Routing|Masquerading|Host Routing"
```

## G3 · The voting app on Cilium

```bash
kubectl create namespace voting-uat
kubectl label namespace voting-uat pod-security.kubernetes.io/enforce=restricted
helm install uat ~/k8s-advanced/2-helm/charts/environments/uat -n voting-uat
kubectl get pods -n voting-uat -o wide -w
```

- Cilium gives every Pod an **identity** derived from its labels. Policies match identities, not IPs, so a Pod keeps its permissions when its IP changes:

```bash
kubectl get ciliumendpoints -n voting-uat
kubectl get ciliumidentities | head
```

## G4 · Services without iptables

- No KUBE chains on the node:

```bash
docker exec cilium-worker sh -c 'iptables-save | grep -c "KUBE-SVC"'
```

- The Services live in **eBPF maps** in the kernel: Service IP:port → backends, looked up per packet (a hash lookup, no chain walk):

```bash
kubectl get svc -n voting-uat
kubectl exec -n kube-system ds/cilium -c cilium-agent -- cilium-dbg service list | grep -E "Frontend|10.96"
kubectl exec -n kube-system ds/cilium -c cilium-agent -- cilium-dbg bpf lb list | head -20
```

- Cilium translates at the **socket**: when a Pod calls `connect()` to a Service IP, the destination is switched to a Pod IP right there, before a packet even exists.

## G5 · Overlay on the wire: VXLAN and MTU

- Cilium's devices on a node, and the MTU:

```bash
docker exec cilium-worker ip -d link show cilium_vxlan
docker exec cilium-worker ip -o link | grep -E "eth0|cilium|lxc" | awk '{print $2, $4, $5}'
kubectl exec -n voting-uat deploy/result -- cat /sys/class/net/eth0/mtu
```

- Node `eth0` 1500, Pod `eth0` smaller: the VXLAN header (~50 bytes) must fit inside the node's packets.
- See the wrapping: tcpdump on the node's `eth0`, UDP port 8472 (VXLAN):

```bash
kubectl debug node/cilium-worker -it --profile=sysadmin --image=nicolaka/netshoot:v0.13
```

```bash
tcpdump -ni eth0 udp port 8472 -c 6 -v
```

- In another terminal, make cross-node traffic:

```bash
kubectl run client --image=busybox:1.36 --restart=Never -- sleep 3600
kubectl wait --for=condition=Ready pod/client --timeout=60s
for i in 1 2 3 4 5; do kubectl exec client -- wget -qO- -T 3 --post-data "vote=a" http://vote.voting-uat > /dev/null; done
```

- Each line: outer **node IPs** (172.18.x.x) over UDP 8472, inner **Pod IPs** (10.0.x.x) inside. Compare part B6: kindnet sent Pod IPs bare. `exit` the debug shell.

## G6 · Hubble and a layer-7 policy

- Flows of the app (the agent has the Hubble CLI built in; each agent sees its own node):

```bash
kubectl exec -n kube-system ds/cilium -c cilium-agent -- hubble observe --namespace voting-uat --last 20
kubectl exec -n kube-system ds/cilium -c cilium-agent -- hubble observe --namespace voting-uat --to-port 5432 --last 10
```

- The service map, all nodes merged by hubble-relay (opens http://localhost:12000; Ctrl+C when done):

```bash
cilium hubble ui
```

- Read [`cilium-vote-l7.yaml`](cilium-vote-l7.yaml): vote accepts only `GET /`, `GET /static/...` and `POST /`.

```bash
kubectl exec client -- wget -S -qO- -T 3 http://vote.voting-uat/admin 2>&1 | grep "HTTP/"
kubectl apply -f cilium-vote-l7.yaml
sleep 5
kubectl exec client -- wget -qO- -T 3 http://vote.voting-uat/ | grep -o "<title>.*</title>"
kubectl exec client -- wget -S -qO- -T 3 http://vote.voting-uat/admin 2>&1 | grep "HTTP/"
kubectl exec -n kube-system ds/cilium -c cilium-agent -- hubble observe --namespace voting-uat --protocol http --last 10
```

- Before: `404` from vote. After: `403` from Cilium's Envoy proxy; vote never saw the request. Hubble shows method, path and verdict.

## G7 · Clean up part G

```bash
kind delete cluster --name cilium
docker start voting-control-plane voting-worker voting-worker2 voting-worker3
kubectl config use-context kind-voting
kubectl get nodes
kubectl delete pod netlab
```

---

## Checkpoint

- Name the Linux pieces behind a Pod's network. Which did the CNI create in B4?
- What runs the CNI binary, when, and where are its config and binaries?
- worker → db on another node with kindnet: what are the source and destination IPs on the node's `eth0`? With Cilium VXLAN?
- A Service IP: which interface has it? Who rewrites it, on which node, and what remembers the rewrite?
- How does iptables split traffic between 3 Pods? Why is that a problem with 5,000 Services?
- `externalTrafficPolicy: Local`: which nodes answer, and what does the Pod see as client IP?
- `db` vs `db-headless`: what does DNS return for each?
- Why does `vote` resolve inside `voting-prod` but not from `default`? What does `ndots:5` cost?
- Does HAProxy send traffic to the Service IP or to Pod IPs?
- Calico vs Cilium: name one strength of each and one policy a Kubernetes NetworkPolicy cannot express.
