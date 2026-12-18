# Mini Kafka Operator — hands-on Kubernetes lab

**ILABX | Java 21 · Vert.x · Fabric8 · kind**

This is a deliberately small teaching operator, inspired by the Kubernetes operator pattern used by systems such as Strimzi. It is independent of Strimzi and does not install Kafka.

The "broker" is a normal BusyBox Pod that prints a heartbeat every five seconds. There is no Kafka protocol, Kafka binary, port, Service, storage, ZooKeeper or KRaft.

## 1. Architecture

```mermaid
flowchart TD
  U["Trainer: kubectl apply broker-1.yaml"] --> API["Kubernetes API server"]
  API --> CR["KafkaBroker CR: broker-1"]
  T["Vert.x timer: every 3 seconds"] --> C["Java reconciler"]
  C -->|"List KafkaBroker CRs; get Pods"| API
  C -->|"Create / delete Pod; update CR status"| API
  CR -. "Owner reference by UID" .-> P["Pod: broker-1"]
  P --> B["BusyBox: print heartbeat"]
  K["Built-in garbage collector"] -->|"Delete owned Pod when CR is deleted"| P
```

**CRD** defines the new API type. **CR** is one desired broker. **Controller** compares desired state with actual state and takes corrective action. Together, domain-specific custom resources and a controller form an operator.

| Resource | Name | Responsibility |
|---|---|---|
| CRD | kafkabrokers.ilabx.io | Register the custom API |
| CR | broker-1 | Request one mock broker |
| Operator Deployment | kafka-operator | Run the Java controller |
| Pod | broker-1 | Simulate one Kafka broker |
| Role / RoleBinding | kafka-operator | Limit API privileges to kafka-demo |

## 2. Prerequisites

- Existing kind cluster and working Docker (or create a separate training cluster).
- kubectl, kind, and a shell.
- Internet access to pull the base and mock images and Maven dependencies on the first build.
- Java 21 and Maven 3.9+ only needed for the local-running option; Docker builds the project without either on your host.

Run commands from this project directory. Commands assume Bash or Zsh. No Helm required.

Check context before making changes:

```bash
kind get clusters
kubectl config current-context
kubectl get nodes
```

If needed, create a new dedicated cluster (do not run this if you want to use an existing cluster):

```bash
kind create cluster --name operator-demo
```

Set the existing kind cluster name; for a default kind cluster it is usually `kind`.

```bash
CLUSTER=kind
# For the new dedicated cluster, use CLUSTER=operator-demo instead.
kubectl config use-context "kind-$CLUSTER"
```

## Lab 1 — Create the CRD and a CR, with no controller

```bash
kubectl apply -f k8s/00-namespace.yaml
kubectl apply -f k8s/01-crd.yaml
kubectl wait --for=condition=Established crd/kafkabrokers.ilabx.io --timeout=60s
kubectl api-resources --api-group=ilabx.io
kubectl explain kafkabroker.spec

kubectl apply -f examples/broker-1.yaml
kubectl get kb -n kafka-demo
kubectl get pods -n kafka-demo
```

Expected in a fresh namespace:

```text
NAME       PHASE   READY   POD   AGE
broker-1                         ...
No resources found in kafka-demo namespace.
```

The API server stores the CR. It does NOT create a Pod. Why? A CRD adds a data type, not automation.

## Lab 2 — Build and start the controller

Choose **A or B**, not both.

### A. Run in kind (recommended)

```bash
docker build -t mini-kafka-operator:1.0.0 .
kind load docker-image mini-kafka-operator:1.0.0 --name "$CLUSTER"

# Optional: preload the standalone mock-broker image into kind.
docker pull busybox:1.36.1
kind load docker-image busybox:1.36.1 --name "$CLUSTER"

kubectl apply -f k8s/02-rbac.yaml
kubectl apply -f k8s/03-operator.yaml
kubectl rollout status deployment/kafka-operator -n kafka-demo --timeout=120s
```

### B. Run locally from an IDE or terminal

After Lab 1, open this Maven project in IntelliJ IDEA. Select JDK 21 and run Main.java with the environment variable WATCH_NAMESPACE=kafka-demo. Fabric8 uses your current kubeconfig.

Or launch from the terminal:

```bash
mvn clean package
WATCH_NAMESPACE=kafka-demo java -jar target/operator.jar
```

Keep the Java process running in its own terminal for later labs. The local option uses **your kubeconfig permissions**, not the ServiceAccount. Do not deploy the in-cluster controller at the same time. Stop the local process with Ctrl+C.

## Lab 3 — Observe reconciliation and status

```bash
kubectl get kb,pods -n kafka-demo
kubectl wait --for=condition=Ready pod/broker-1 -n kafka-demo --timeout=120s
kubectl get kb -n kafka-demo
kubectl logs broker-1 -n kafka-demo --tail=5
```

After the next reconciliation cycle, expected:

```text
NAME       PHASE   READY   POD        AGE
broker-1   Ready   true    broker-1   ...
```

Mock heartbeat:

```text
broker-1: mock Kafka broker is alive
broker-1: mock Kafka broker is alive
```

Inspect controller logs (in-cluster option A):

```bash
kubectl logs deployment/kafka-operator -n kafka-demo -f
```

Expected sequence (illustrative):

```text
Operator started; namespace=kafka-demo, interval=3s
[CREATE] broker-1
[STATUS] broker-1 -> Pending
[STATUS] broker-1 -> Ready
```

Status reflects the Pod Ready condition. It is NOT Kafka readiness.

## Lab 4 — Demonstrate two separate custom resources

```bash
kubectl apply -f examples/broker-2.yaml
kubectl get kb,pods -n kafka-demo
```

The same controller creates broker-2 independently. Each custom resource owns one corresponding Pod. This is **not** a multi-broker Kafka cluster.

## Lab 5 — Demonstrate operator self-healing

Terminal 1:

```bash
kubectl get pods -n kafka-demo -w
```

Terminal 2:

```bash
kubectl get pod broker-1 -n kafka-demo -o jsonpath='{.metadata.uid}'; echo
kubectl delete pod broker-1 -n kafka-demo
# Wait until the new pod appears in terminal 1.
kubectl get pod broker-1 -n kafka-demo -o jsonpath='{.metadata.uid}'; echo
```

The new Pod has the same name but a different UID. The custom controller knows that the CR still exists, so it creates a new Pod on a later cycle.

To prove that it is the custom controller, repeat the test while the operator is stopped (Option A):

```bash
kubectl scale deployment/kafka-operator -n kafka-demo --replicas=0
kubectl wait --for=delete pod -l app=kafka-operator -n kafka-demo --timeout=60s
kubectl delete pod broker-1 -n kafka-demo
kubectl get pod broker-1 -n kafka-demo
# Expected: NotFound. No Deployment or StatefulSet owns the broker.
kubectl scale deployment/kafka-operator -n kafka-demo --replicas=1
kubectl rollout status deployment/kafka-operator -n kafka-demo
kubectl get pods -n kafka-demo -w
```

For option B, use Ctrl+C to stop the local Java process, delete the broker Pod, confirm it stays absent, and restart Java. A healthy container crashing inside an existing Pod is handled by kubelet's restart policy, which is different from operator recreation of the entire Pod.

## Lab 6 — Change desired state

```bash
kubectl patch kb broker-1 -n kafka-demo --type=merge \
  -p '{"spec":{"message":"broker-1: NEW configuration"}}'
kubectl get pods -n kafka-demo -w
```

The controller detects a difference in the container environment. Environment variables of an existing Pod cannot be updated in place, so it deletes the old Pod and creates a new one on a subsequent cycle. Once the new Pod becomes ready, verify:

```bash
kubectl logs broker-1 -n kafka-demo --tail=3
kubectl get kb broker-1 -n kafka-demo -o yaml
```

Expected new heartbeat: `broker-1: NEW configuration`.

## Lab 7 — Prove drift correction without changing the CR

```bash
kubectl set image pod/broker-1 broker=busybox:1.35 -n kafka-demo
# Watch the Pod being replaced; then inspect the final image:
kubectl get pod broker-1 -n kafka-demo -o jsonpath='{.spec.containers[0].image}'; echo
```

After reconciliation completes, the desired image is restored to `busybox:1.36.1`. The comparison checks the image, command, args and mock message. It is not a complete arbitrary Pod spec diff.

## Lab 8 — Owner references and deletion

```bash
kubectl get pod broker-1 -n kafka-demo -o jsonpath='{.metadata.ownerReferences}'; echo
kubectl delete kb broker-1 -n kafka-demo
kubectl get kb,pods -n kafka-demo
```

The Pod may take a few seconds to disappear. Kubernetes garbage collection uses the owner reference containing the custom resource UID; no special delete handler or finalizer is required. broker-2 is unaffected.

## Lab 9 — Explore RBAC and idempotency

```bash
kubectl auth can-i list kafkabrokers.ilabx.io \
  --as=system:serviceaccount:kafka-demo:kafka-operator -n kafka-demo
kubectl auth can-i create pods \
  --as=system:serviceaccount:kafka-demo:kafka-operator -n kafka-demo
kubectl auth can-i delete secrets \
  --as=system:serviceaccount:kafka-demo:kafka-operator -n kafka-demo
```

With a fresh RBAC setup: yes, yes, no. The operator has no cluster-admin grant.

Re-apply broker-2.yaml repeatedly. Its Pod UID should stay unchanged. A stable desired state should not cause repeated writes or new Pods.

## 3. Code walkthrough

1. `Main.java`: initialize the Vert.x runtime.
2. `KafkaOperatorVerticle.java`: start a 3-second periodic timer; execute API operations on a worker thread; avoid overlapping reconcile cycles.
3. `KafkaBrokerReconciler.java`: define the custom API context; list CRs; read actual Pod; create when missing; replace on relevant drift; update status only when it changes.
4. `01-crd.yaml`: schema, status subresource and kubectl printer columns.
5. `02-rbac.yaml`: namespace-scoped permissions.
6. `03-operator.yaml`: deploy a single operator replica using the ServiceAccount.

Core algorithm:

```text
every 3 seconds:
  list KafkaBroker resources
  for each:
    skip deleting CRs
    get Pod with same name
    if no Pod: create with owner reference
    else if another resource owns Pod: report Conflict; do not touch it
    else if terminating: wait for the next cycle
    else if wrong image/command/message or Failed: delete owned Pod
    else: keep Pod
    update CR status only if it changed
```

## 4. Troubleshooting

| Symptom | Check |
|---|---|
| "no matches for kind KafkaBroker" | Install CRD and wait for Established. |
| CR exists but there is no Pod | Check operator logs, active context, namespace and RBAC. |
| Operator image pull failure | Verify exact image tag and correct kind cluster used for kind load. |
| Broker image pull failure | Check kubectl describe pod; preload BusyBox image if needed. |
| CR reports Conflict | An unrelated Pod already uses the CR name. Inspect ownerReferences; remove/rename only your own lab object. |
| CR remains Pending | Inspect Pod events, container state and readiness. |
| Local Java cannot connect | Verify kubeconfig/current context and local API access. |
| Build dependency download failure | Verify Maven Central access and Docker network/proxy. |

```bash
kubectl get events -n kafka-demo --sort-by=.metadata.creationTimestamp
kubectl describe pod broker-1 -n kafka-demo
kubectl logs deployment/kafka-operator -n kafka-demo --tail=50
```

## 5. Cleanup

This removes the dedicated namespace and its lab resources. The CRD is cluster-wide; deleting it deletes **all KafkaBroker CRs for this CRD throughout the cluster**. Do that only if this CRD is exclusively for the lab.

```bash
kubectl delete namespace kafka-demo
kubectl delete crd kafkabrokers.ilabx.io
# Optional: if this is your disposable, dedicated lab cluster only:
# kind delete cluster --name operator-demo
```

If using option B, stop Java first.

## 6. Scope and learning progression

This project intentionally uses periodic list/reconcile instead of a Kubernetes watch or informer. That keeps the demo short, makes recovery visible, and automatically retries API failures on the next tick. Production operators generally use watches/informers plus a rate-limited work queue, leader election, resource-version-aware writes, more robust ownership/deletion protections, and richer conditions. A single operator replica is assumed here.

Suggested next exercise: add a Fabric8 watch/informer that triggers reconciliation on CR/Pod events, retaining periodic reconciliation as a recovery path. Then move from one Pod per CR to a StatefulSet and finally an actual Kafka broker.

References:
- https://kubernetes.io/docs/concepts/extend-kubernetes/api-extension/custom-resources/
- https://kubernetes.io/docs/concepts/architecture/controller/
- https://github.com/fabric8io/kubernetes-client
- https://vertx.io/docs/vertx-core/java/

## 7. Validation performed

- Java source and test source compiled for Java 21 against the pinned Vert.x and Fabric8 APIs using the Eclipse Java compiler.
- Four JUnit tests passed: Pod generation/ownership, changed message, changed image and mismatched owner UID.
- All YAML documents parsed successfully.
- Full Maven dependency resolution could not run in the preparation environment; a live kind cluster and Docker were unavailable. Build the image and execute the labs locally to validate deployment and live API behavior.
