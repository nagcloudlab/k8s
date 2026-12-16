# Lab 3 · Schedule Pods

Goal: control where Pods run, and see why they do not. Covers:
- how the scheduler filters and scores nodes
- nodeName, nodeSelector, node affinity
- Pod affinity and anti-affinity, topology spread
- taints and tolerations
- requests and Pending Pods
- priority and preemption
- cordon, drain and PodDisruptionBudgets

Builds on: [Lab 2](../2-create-pod/lab.md) (notify and payments Deployments in `payments`). Next: [Lab 4 · Storage](../4-storage-with-pod/lab.md).

Time: about 90 minutes.

---

## Before you start

```bash
cd learner/k8s/labs/3-schedule-pod
kubectl get deploy -n payments
```

- If notify or payments is missing, apply them from lab 2.

```bash
kubectl apply -f ../2-create-pod/09-configmap.yaml -f ../2-create-pod/10-secret.yaml -f ../2-create-pod/17-deployment-notify.yaml -f ../2-create-pod/18-service-notify.yaml -f ../2-create-pod/19-deployment-payments.yaml
```

---

## 1 · What the scheduler sees

- Where everything runs now. The NODE column is the scheduler's decision.

```bash
kubectl get pods -n payments -o wide
```

- Each node's labels. The scheduler matches against these.

```bash
kubectl get nodes --show-labels
```

- The well-known labels, as columns.

```bash
kubectl get nodes -L kubernetes.io/hostname,kubernetes.io/os,kubernetes.io/arch
```

- Capacity, allocatable (what Pods may reserve) and what is already requested.

```bash
kubectl describe node payments-worker | grep -A6 -E "^Allocatable|Allocated resources"
```

- The taints. The control plane has one, so ordinary Pods avoid it.

```bash
kubectl get nodes -o custom-columns=NAME:.metadata.name,TAINTS:.spec.taints
```

- A scheduling decision, as an event (`Scheduled … assigned … to …`).

```bash
kubectl get events -n payments --field-selector reason=Scheduled --sort-by=.lastTimestamp | tail -3
```

---

## 2 · nodeName: no scheduler at all

- Read [`01-pod-nodename.yaml`](01-pod-nodename.yaml): the node is written in the Pod.

```bash
kubectl apply -f 01-pod-nodename.yaml -n default
kubectl get pod pinned -n default -o wide
```

- No `Scheduled` event: the scheduler never touched it.

```bash
kubectl get events -n default --field-selector involvedObject.name=pinned
```

---

## 3 · nodeSelector and labels

- Read [`02-pod-nodeselector.yaml`](02-pod-nodeselector.yaml): needs a node labelled `disk=ssd`. None has it yet.

```bash
kubectl apply -f 02-pod-nodeselector.yaml -n default
```

- Pending. The event names the reason: `didn't match Pod's node affinity/selector`.

```bash
kubectl get pod needs-ssd -n default
kubectl describe pod needs-ssd -n default | tail -3
```

- Label a worker. The waiting Pod is scheduled within seconds.

```bash
kubectl label node payments-worker disk=ssd
kubectl get pod needs-ssd -n default -o wide
```

- Give the workers zone labels for the next steps (only the workers: the control plane runs no apps).

```bash
kubectl label node payments-worker zone=zone-a
kubectl label node payments-worker2 zone=zone-b
kubectl label node payments-worker3 zone=zone-b
kubectl get nodes -L zone,disk
```

- Removing a label later does **not** move running Pods ("IgnoredDuringExecution").

```bash
kubectl label node payments-worker disk-
kubectl get pod needs-ssd -n default -o wide
kubectl label node payments-worker disk=ssd
```

---

## 4 · Node affinity: hard rules and soft wishes

- Read [`03-pod-node-affinity.yaml`](03-pod-node-affinity.yaml):
  - required: zone-a or zone-b
  - preferred (weight 80): disk=ssd

```bash
kubectl apply -f 03-pod-node-affinity.yaml -n default
kubectl get pod affinity-demo -n default -o wide
```

- It lands on `payments-worker`: all three workers pass the rule; the ssd one scores higher.
- Other operators: `NotIn`, `Exists`, `DoesNotExist`, `Gt`, `Lt`.

```bash
kubectl explain pod.spec.affinity.nodeAffinity.requiredDuringSchedulingIgnoredDuringExecution.nodeSelectorTerms.matchExpressions.operator
```

---

## 5 · Requests decide what fits

- Read [`04-big-request.yaml`](04-big-request.yaml): asks for 64 CPUs.

```bash
kubectl apply -f 04-big-request.yaml -n default
```

- Pending for ever. The message is a filter report: why each node failed.

```bash
kubectl describe pod too-big -n default | tail -3
```

- The scheduler counts **requests**, not real use. Look at a worker's tally.

```bash
kubectl describe node payments-worker | grep -A8 "Allocated resources"
```

- Clean up the default namespace.

```bash
kubectl delete pod --all -n default
```

---

## 6 · Pod anti-affinity: spread copies apart

- Read [`05-notify-anti-affinity.yaml`](05-notify-anti-affinity.yaml): never two `notify-spread` Pods on one node (`topologyKey: kubernetes.io/hostname`).

```bash
kubectl apply -f 05-notify-anti-affinity.yaml
kubectl get pods -l app=notify-spread -o wide
```

- Three workers, four replicas: the fourth stays Pending. A hard rule is a hard rule. The scheduler's reason (give it a few seconds):

```bash
kubectl get events --field-selector reason=FailedScheduling -o custom-columns=POD:.involvedObject.name,WHY:.message | grep notify-spread
```

- Change `requiredDuringScheduling…` to a soft rule in the file to see the difference:

```yaml
        podAntiAffinity:
          preferredDuringSchedulingIgnoredDuringExecution:
          - weight: 100
            podAffinityTerm:
              labelSelector:
                matchLabels: { app: notify-spread }
              topologyKey: kubernetes.io/hostname
```

```bash
kubectl apply -f 05-notify-anti-affinity.yaml
kubectl get pods -l app=notify-spread -o wide
```

- All four run now; two share a node because they must.

---

## 7 · Pod affinity: keep things together

- Read [`06-cache-pod-affinity.yaml`](06-cache-pod-affinity.yaml): each cache Pod must sit on a node that runs a payments Pod.

```bash
kubectl apply -f 06-cache-pod-affinity.yaml
kubectl get pods -l 'app in (payments,payments-cache)' -o wide
```

- Scale payments down to 1: running caches stay (IgnoredDuringExecution), but new ones only go next to payments.

```bash
kubectl scale deploy payments --replicas=1
kubectl rollout restart deploy payments-cache
kubectl get pods -l 'app in (payments,payments-cache)' -o wide
```

- Put payments back to 2 and clean up.

```bash
kubectl scale deploy payments --replicas=2
kubectl delete -f 05-notify-anti-affinity.yaml -f 06-cache-pod-affinity.yaml
```

---

## 8 · Topology spread constraints

- Read [`07-notify-topology-spread.yaml`](07-notify-topology-spread.yaml):
  - across `zone`: at most 1 apart, a hard rule
  - across hostnames: as even as possible, a soft rule

```bash
kubectl apply -f 07-notify-topology-spread.yaml
```

- zone-a has one node, zone-b has two. Count per node: `payments-worker` gets 2, the two zone-b workers 1 each. The zone rule is hard (2 and 2 per zone), so it wins over the soft wish for 1 per node.

```bash
kubectl get pods -l app=notify-zones -o wide --no-headers | awk '{print $7}' | sort | uniq -c
```

- Scale to 6: 3 per zone, so `payments-worker` holds 3 and the zone-b workers share the other 3.

```bash
kubectl scale deploy notify-zones --replicas=6
kubectl get pods -l app=notify-zones -o wide --no-headers | awk '{print $7}' | sort | uniq -c
```

- `matchLabelKeys: [pod-template-hash]` counts only the current version's Pods, so rollouts spread correctly too.
- Clean up.

```bash
kubectl delete -f 07-notify-topology-spread.yaml
```

---

## 9 · Taints and tolerations

- A taint repels Pods. Reserve `payments-worker2` for batch work, and label it so batch Pods can find it.

```bash
kubectl taint node payments-worker2 dedicated=batch:NoSchedule
kubectl label node payments-worker2 dedicated=batch
```

- An ordinary Pod avoids it.

```bash
kubectl run plain -n default --image=busybox:1.36 -- sleep 3600
kubectl get pod plain -n default -o wide
```

- Read [`08-pod-toleration.yaml`](08-pod-toleration.yaml): it tolerates the taint **and** selects the node.
  - A toleration only allows the Pod onto the node.
  - The selector makes it go there.

```bash
kubectl apply -f 08-pod-toleration.yaml -n default
kubectl get pod batch-worker -n default -o wide
```

- `NoSchedule` does not touch Pods already running. `NoExecute` evicts them. Try it, and watch notify Pods leave worker2.

```bash
kubectl get pods -n payments -o wide | grep worker2
kubectl taint node payments-worker2 dedicated=batch:NoExecute
kubectl get pods -n payments -o wide | grep worker2
```

- The second grep prints nothing (or only Pods still terminating): everything without a matching toleration was evicted and recreated on the other workers.

- Remove both taints (the trailing `-` removes) and the label.

```bash
kubectl taint node payments-worker2 dedicated-
kubectl label node payments-worker2 dedicated-
kubectl get nodes -o custom-columns=NAME:.metadata.name,TAINTS:.spec.taints
```

- The control plane's taint works the same way. Read [`09-pod-control-plane.yaml`](09-pod-control-plane.yaml).

```bash
kubectl apply -f 09-pod-control-plane.yaml -n default
kubectl get pod on-control-plane -n default -o wide
```

- Every Pod gets two automatic tolerations: `not-ready` and `unreachable`, for 300 s. This is the five minutes you saw in lab 2, E4.

```bash
kubectl get pod plain -n default -o jsonpath='{range .spec.tolerations[*]}{.key} {.effect} {.tolerationSeconds}{"\n"}{end}'
```

```bash
kubectl delete pod --all -n default
```

---

## 10 · Priority and preemption

- Read [`10-priorityclasses.yaml`](10-priorityclasses.yaml):
  - `payments-critical` (100000)
  - `batch-low` (100, never preempts)

```bash
kubectl apply -f 10-priorityclasses.yaml
kubectl get priorityclass
```

- Work out CPU sizes from your nodes:
  - the filler takes 70% of a worker
  - the urgent Pod needs 50%
  - so both cannot fit on one node

```bash
ALLOC=$(kubectl get node payments-worker -o jsonpath='{.status.allocatable.cpu}')
FILL=$((ALLOC*700))m; URG=$((ALLOC*500))m; echo "filler=$FILL urgent=$URG"
```

- Read [`11-filler-low.yaml`](11-filler-low.yaml): one low-priority filler on each of the three workers. Apply it with the size filled in.

```bash
sed "s/CPU_PER_WORKER/$FILL/" 11-filler-low.yaml | kubectl apply -f -
kubectl get pods -l app=filler -o wide
```

- Watch in the second terminal.

```bash
kubectl get pods -o wide -w
```

- Read [`12-urgent-high.yaml`](12-urgent-high.yaml) and apply it.

```bash
sed "s/CPU_PER_WORKER/$URG/" 12-urgent-high.yaml | kubectl apply -f -
```

- In the watch:
  - a filler Pod is terminated (preempted)
  - `urgent` runs on that node once the filler is gone (busybox ignores SIGTERM, so about 30 s)
  - the replacement filler is Pending

```bash
kubectl get events --field-selector reason=Preempted
kubectl get pod urgent -o wide
```

- payments and notify could use `priorityClassName: payments-critical` too. Clean up.

```bash
kubectl delete deploy filler
kubectl delete pod urgent
```

---

## 11 · Cordon, drain and a PodDisruptionBudget

- Read [`13-pdb-notify.yaml`](13-pdb-notify.yaml): keep at least 2 notify Pods available during voluntary disruptions.

```bash
kubectl apply -f 13-pdb-notify.yaml
kubectl get pdb notify
```

- `ALLOWED DISRUPTIONS` is 1: three Pods, two must stay.
- notify left worker2 in step 9 and nothing moved it back. Spread it over the three workers again, so worker2 has a notify Pod to protect.

```bash
kubectl rollout restart deploy/notify
kubectl rollout status deploy/notify
kubectl get pods -l app=notify -o wide
```

- Cordon: no new Pods on worker2. Running ones stay. STATUS shows `SchedulingDisabled`.

```bash
kubectl cordon payments-worker2
kubectl get nodes
```

- Drain: evict everything (except DaemonSet Pods) to prepare the node for maintenance.

```bash
kubectl drain payments-worker2 --ignore-daemonsets --delete-emptydir-data
```

- Watch the output. With one notify Pod on worker2 the eviction goes straight through (1 disruption allowed). With two, the second is refused ("would violate the pod's disruption budget") and retried until a replacement is ready elsewhere.
- Bare Pods block a drain (nothing would recreate them); `--force` deletes them anyway.
- Everything now runs on `payments-worker` and `payments-worker3`.

```bash
kubectl get pods -n payments -o wide
```

- Uncordon. Nothing moves back on its own.

```bash
kubectl uncordon payments-worker2
kubectl get pods -n payments -o wide
```

- To spread notify again, roll it.

```bash
kubectl rollout restart deploy/notify
kubectl get pods -l app=notify -o wide
```

---

## Clean up

- Keep the node labels (`zone`, `disk`) and the PriorityClasses: later labs do not depend on them, but they do no harm.

```bash
kubectl get pods -n default
kubectl get pods -n payments -o wide
```

---

## Checkpoint

- `needs-ssd` was Pending until you labelled a node. Which part of the scheduler rejected the nodes: filtering or scoring?
- What is the difference between `nodeSelector` + a toleration and a toleration alone?
- Why did the third `notify-spread` Pod stay Pending, and what changed with the soft rule?
- `NoSchedule` vs `NoExecute`: which one moved running Pods?
- During the drain, what made one eviction wait?
