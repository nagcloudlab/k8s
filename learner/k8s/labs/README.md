# Kubernetes labs

Hands-on labs for the Kubernetes part of the course. Each lab builds on the one before, on one KinD cluster called `payments`, with one story:

- **payments** (Spring Boot, port 8080): the front door. It saves a payment and asks notify to send the SMS.
- **notify** (Node, port 8080): sends the SMS.
- **payments-db** (PostgreSQL): from lab 4.

Small single-concept demos use small public images instead:

| Image | Used for |
|---|---|
| `busybox` | init containers, Jobs, volumes |
| `nginx` | shared Pod networking |
| `traefik/whoami` | load balancing (it replies with its own name) |
| `polinux/stress` | memory limits |
| `nicolaka/netshoot` | network debugging |
| `postgres` | the database |
| `redis` | Pod affinity |
| `traefik` | the Ingress controller |

| Lab | Topic | Main ideas | Time |
|---|---|---|---|
| [1 · Create a cluster](1-create-cluster/lab.md) | KinD | cluster from a file, kubeconfig, namespace, architecture inside the cluster, API discovery, node failure | 45 min |
| [2 · Pods and workloads](2-create-pod/lab.md) | Pods, Deployments | building the images and `kind load`, Pod spec, lifecycle and restart policies, sidecars and init containers, ConfigMaps and Secrets, probes, resources and QoS, ReplicaSet, Deployment, self-healing and node failure, rollout and rollback, DaemonSet, Job, CronJob | 3 h |
| [3 · Scheduling](3-schedule-pod/lab.md) | Placement | nodeSelector, node and Pod affinity, topology spread, taints and tolerations, priority and preemption, cordon, drain, PodDisruptionBudget | 90 min |
| [4 · Storage](4-storage-with-pod/lab.md) | Volumes | emptyDir, hostPath, PV and PVC, StorageClasses, reclaim policies, payments-db StatefulSet, payments on PostgreSQL, projected volumes | 90 min |
| [5 · Networking](5-networking-with-pod/lab.md) | Services, Ingress | Pod networking, ClusterIP, kube-proxy, DNS, readiness and endpoints, NodePort on 8443, headless, ExternalName, then Ingress with Traefik taking over 8443 | 2 h |
| [6 · Security](6-secure-pod/lab.md) | Securing it | ServiceAccounts, RBAC and can-i, a user with a client certificate, Secrets in etcd, securityContext, Pod Security Admission, NetworkPolicies (default deny, then allow), TLS on the Ingress | 2 h |
| 7 · Helm | coming later | | |
| 8 · CRDs and operators | coming later | | |
| 9 · Monitoring | coming later | | |
| 10 · Autoscaling | coming later | | |

How to use a lab:

- Every command has a bullet above it saying what it does and what to notice. Read the bullet first, then run the command.
- YAML files are numbered in the order the lab uses them. Read each one before you apply it.
- Run commands from the lab's own folder.
- Each lab ends with checkpoint questions. Answer them before moving on.

Written for an Ubuntu VM with Docker Engine, `kind` and `kubectl`. Lab 1 lists the setup.
