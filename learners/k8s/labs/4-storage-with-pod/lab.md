# Lab 4 · Storage with Pods

Goal: learn where Pod data lives and how long it lasts. Covers:
- `emptyDir` and `hostPath`
- PersistentVolumes and claims, static and dynamic
- StorageClasses and reclaim policies
- payments-db as a StatefulSet with its own disk, then payments switched from memory to PostgreSQL
- projected volumes

Builds on: [Lab 3](../3-schedule-pod/lab.md) (notify, payments, notify-config and notify-secret in `payments`). Next: [Lab 5 · Networking](../5-networking-with-pod/lab.md).

Time: about 90 minutes.

---

## Before you start

```bash
cd learners/k8s/labs/4-storage-with-pod
kubectl get deploy,cm,secret -n payments
```

- The rule for the whole lab: **a container's own filesystem dies with the container**. Prove it first.

```bash
kubectl run tmpfs-test -n default --image=busybox:1.36 -- sh -c "echo hello > /data.txt; sleep 3600"
kubectl exec tmpfs-test -n default -- cat /data.txt
kubectl delete pod tmpfs-test -n default
kubectl run tmpfs-test -n default --image=busybox:1.36 -- sleep 3600
kubectl exec tmpfs-test -n default -- cat /data.txt
kubectl delete pod tmpfs-test -n default
```

- The second `cat` fails: new Pod, new filesystem.

---

## 1 · emptyDir: scratch space for one Pod

- Read [`01-emptydir.yaml`](01-emptydir.yaml): a writer appends the time every 5 s; a reader mounts the same folder read-only.

```bash
kubectl apply -f 01-emptydir.yaml -n default
```

- The reader sees what the writer wrote: shared between containers.

```bash
kubectl exec scratch -n default -c reader -- tail -3 /data/times.txt
```

- Read-only means read-only.

```bash
kubectl exec scratch -n default -c reader -- sh -c "echo x > /data/x"
```

- An emptyDir survives a **container** restart. Stop the writer container on its node (`crictl` is the node's container tool): the kubelet starts it again, RESTARTS becomes 1, and the file is still there.

```bash
NODE=$(kubectl get pod scratch -n default -o jsonpath='{.spec.nodeName}')
docker exec $NODE sh -c 'crictl stop $(crictl ps --name writer -q)'
kubectl get pod scratch -n default
kubectl exec scratch -n default -c reader -- wc -l /data/times.txt
```

- It does not survive the **Pod**. Where does it live? In a folder on the node, named after the Pod's UID.

```bash
UID_=$(kubectl get pod scratch -n default -o jsonpath='{.metadata.uid}')
docker exec $NODE ls /var/lib/kubelet/pods/$UID_/volumes/kubernetes.io~empty-dir/work
```

- Delete the Pod and look again: the folder is gone.

```bash
kubectl delete pod scratch -n default
docker exec $NODE ls /var/lib/kubelet/pods/$UID_ 2>&1 | head -1
```

## 2 · emptyDir in memory

- Read [`02-emptydir-memory.yaml`](02-emptydir-memory.yaml): `medium: Memory`, `sizeLimit: 16Mi`.

```bash
kubectl apply -f 02-emptydir-memory.yaml -n default
```

- It is a tmpfs (RAM), 16 MiB in size.

```bash
kubectl exec ramdisk -n default -- df -h /cache
```

- Try to write 20 MiB: it stops at 16 MiB, "No space left on device".

```bash
kubectl exec ramdisk -n default -- dd if=/dev/zero of=/cache/big bs=1M count=20
```

- Files in a memory emptyDir count against the container's memory limit. Clean up.

```bash
kubectl delete pod ramdisk -n default
```

## 3 · hostPath: the node's own disk

- Read [`03-hostpath.yaml`](03-hostpath.yaml): mounts the node's `/var/log/pods`, read-only, and is pinned to one node.

```bash
kubectl apply -f 03-hostpath.yaml -n default
```

- The Pod can read every Pod's log folder on that node. This is how log agents (DaemonSets) work.
- It is also why hostPath is dangerous for apps: a Pod that can write host folders can take over the node.

```bash
kubectl exec hostpath-demo -n default -- ls /node-pod-logs
```

- A Pod that moves to another node sees another node's disk: hostPath data does not follow the Pod.

```bash
kubectl delete pod hostpath-demo -n default
```

---

## 4 · Static provisioning: PV and PVC by hand

- The two halves:
  - A **PersistentVolume** (PV) is a piece of storage, cluster-wide, made by an admin.
  - A **PersistentVolumeClaim** (PVC) is a request for storage, in a namespace, made by an app team.
- Prepare the folder on the node (the "admin" part).

```bash
docker exec payments-worker mkdir -p /mnt/reports
```

- Read [`04-pv-static.yaml`](04-pv-static.yaml): 1Gi, ReadWriteOnce, Retain, class `manual`, a `local` volume on payments-worker.

```bash
kubectl apply -f 04-pv-static.yaml
kubectl get pv pv-reports
```

- STATUS `Available`: nobody has claimed it.
- Read [`05-pvc-static.yaml`](05-pvc-static.yaml): asks for 500Mi of class `manual`, from a PV labelled `purpose=reports`.

```bash
kubectl apply -f 05-pvc-static.yaml
kubectl get pvc reports
kubectl get pv pv-reports
```

- Both `Bound`. The claim gets the whole 1Gi: a PV binds to exactly one claim.
- Read [`06-pod-with-pvc.yaml`](06-pod-with-pvc.yaml): the Pod only names the claim.

```bash
kubectl apply -f 06-pod-with-pvc.yaml
kubectl get pod report-writer -o wide
```

- It landed on payments-worker, because the PV can only be used there.
- The file is on the node's disk.

```bash
kubectl exec report-writer -- cat /reports/daily.txt
docker exec payments-worker cat /mnt/reports/daily.txt
```

- Delete and recreate the Pod: the data is still there, with a second line.

```bash
kubectl delete pod report-writer
kubectl apply -f 06-pod-with-pvc.yaml
kubectl exec report-writer -- cat /reports/daily.txt
```

- A claim in use cannot be deleted: it waits (`Terminating`) until no Pod uses it. Try, then look.

```bash
kubectl delete pvc reports --wait=false
kubectl get pvc reports
```

- Delete the Pod: now the claim goes. The PV is `Released`, not `Available`: Retain keeps the data and does not hand it to the next claim.

```bash
kubectl delete pod report-writer
kubectl get pv pv-reports
docker exec payments-worker cat /mnt/reports/daily.txt
```

- An admin decides what to do with a Released PV: clean it and reuse it, or delete it. Delete it here.

```bash
kubectl delete pv pv-reports
```

---

## 5 · Dynamic provisioning with a StorageClass

- KinD comes with one StorageClass, `standard`, marked `(default)`.
  - It uses the local-path provisioner: a folder on the node, created on demand.

```bash
kubectl get storageclass
kubectl describe storageclass standard
```

- The provisioner is a normal Deployment in the cluster.

```bash
kubectl get pods -n local-path-storage
```

- Read [`07-pvc-dynamic.yaml`](07-pvc-dynamic.yaml): no class named, so the default is used; no PV prepared.

```bash
kubectl apply -f 07-pvc-dynamic.yaml
kubectl get pvc notify-data
```

- `Pending` on purpose: `WaitForFirstConsumer` waits for a Pod, so the disk is created on the node where the Pod is scheduled.

```bash
kubectl describe pvc notify-data | tail -3
```

- Read [`08-pod-dynamic.yaml`](08-pod-dynamic.yaml) and apply it.

```bash
kubectl apply -f 08-pod-dynamic.yaml
kubectl get pvc notify-data
kubectl get pv
```

- A PV named `pvc-<uid>` appeared, made by the provisioner. Its reclaim policy is `Delete`.
- Where it lives on the node:

```bash
kubectl get pv $(kubectl get pvc notify-data -o jsonpath='{.spec.volumeName}') -o jsonpath='{.spec.hostPath.path}{.spec.local.path}{"\n"}'
```

- Delete the Pod and the claim: with `Delete`, the PV and the data go too.

```bash
kubectl delete pod notify-data-user
kubectl delete pvc notify-data
kubectl get pv
```

## 6 · A StorageClass that keeps data

- Read [`09-storageclass-retain.yaml`](09-storageclass-retain.yaml): the same provisioner with `reclaimPolicy: Retain`.

```bash
kubectl apply -f 09-storageclass-retain.yaml
kubectl get storageclass
```

- Use it: change `07-pvc-dynamic.yaml` to add `storageClassName: local-retain` under `spec:`, then apply the claim and the Pod again.

```bash
kubectl apply -f 07-pvc-dynamic.yaml -f 08-pod-dynamic.yaml
kubectl get pvc notify-data
```

- Delete both. This time the PV stays, `Released`, with the data.

```bash
kubectl delete pod notify-data-user
kubectl delete pvc notify-data
kubectl get pv
```

- Clean up the released PV (its data folder stays on the node until removed by hand).

```bash
kubectl delete pv $(kubectl get pv -o jsonpath='{.items[?(@.spec.storageClassName=="local-retain")].metadata.name}')
```

- Access modes, for reference:
  - `ReadWriteOnce`: one node at a time
  - `ReadOnlyMany`: many nodes, read-only
  - `ReadWriteMany`: many nodes read-write (needs shared storage such as NFS or a cloud file service; local-path can't do it)
  - `ReadWriteOncePod`: exactly one Pod

---

## 7 · payments-db: a StatefulSet with its own disk

- Read [`10-payments-db-secret.yaml`](10-payments-db-secret.yaml) (lab-only credentials) and [`11-payments-db-statefulset.yaml`](11-payments-db-statefulset.yaml):
  - a headless Service `payments-db` (`clusterIP: None`)
  - a StatefulSet with `serviceName: payments-db`
  - `volumeClaimTemplates`: one PVC per Pod
  - `pg_isready` probes

```bash
kubectl apply -f 10-payments-db-secret.yaml -f 11-payments-db-statefulset.yaml
```

- Wait for PostgreSQL to be ready: the claim is provisioned first, then the database initialises.

```bash
kubectl wait --for=condition=Ready pod/payments-db-0 --timeout=180s
```

- A fixed name, `payments-db-0`: not a random suffix.

```bash
kubectl get statefulset,pods -l app=payments-db
```

- Its claim, named `<template>-<pod>`: `data-payments-db-0`.

```bash
kubectl get pvc
```

- Talk to PostgreSQL.

```bash
kubectl exec -it payments-db-0 -- psql -U payments -d payments -c "select version();"
```

- The stable DNS name: `payments-db-0.payments-db`, for this Pod only. (The full name with a trailing dot skips the search list, so busybox prints only the answer.)

```bash
kubectl run dns -n payments --rm -it --restart=Never --image=busybox:1.36 -- nslookup payments-db-0.payments-db.payments.svc.cluster.local.
```

## 8 · payments stores payments in PostgreSQL

- Read [`12-payments-with-db.yaml`](12-payments-with-db.yaml):
  - an init container waits for port 5432
  - `DB_URL` points at `payments-db-0.payments-db`
  - the user and password come from the Secret
  - readiness now checks the database

```bash
kubectl apply -f 12-payments-with-db.yaml
kubectl rollout status deploy/payments
```

- payments reports `"store":"postgres"`.

```bash
kubectl exec deploy/payments -c payments -- wget -qO- localhost:8080/; echo
```

- Make three payments.

```bash
for a in 100 250 500; do kubectl exec deploy/payments -c payments -- wget -qO- --header 'Content-Type: application/json' --post-data "{\"to\":\"ACC-1001\",\"amount\":$a}" localhost:8080/payments; echo; done
```

- They are rows in the database.

```bash
kubectl exec payments-db-0 -- psql -U payments -d payments -c "select * from payments;"
```

## 9 · The data outlives the Pod

- Delete the database Pod. The StatefulSet recreates it **with the same name**, and it mounts **the same PVC**.

```bash
kubectl delete pod payments-db-0
kubectl get pods -l app=payments-db -w
```

- The rows are still there.

```bash
kubectl exec payments-db-0 -- psql -U payments -d payments -c "select count(*) from payments;"
```

- payments may answer an error for a few seconds while the database restarts: its readiness probe takes it out of traffic meanwhile. Then it works again.

```bash
kubectl exec deploy/payments -c payments -- wget -qO- localhost:8080/payments; echo
```

- Even deleting the whole StatefulSet keeps the PVC: data is never deleted by accident.

```bash
kubectl delete statefulset payments-db
kubectl get pvc
kubectl apply -f 11-payments-db-statefulset.yaml
kubectl wait --for=condition=Ready pod/payments-db-0 --timeout=120s
kubectl exec payments-db-0 -- psql -U payments -d payments -c "select count(*) from payments;"
```

## 10 · Scaling a StatefulSet

- Scale to 2: `payments-db-1` starts only after `payments-db-0` is ready, and gets its own claim.

```bash
kubectl scale statefulset payments-db --replicas=2
kubectl get pods,pvc -l app=payments-db
kubectl get pvc
```

- The headless Service now returns two Pod IPs (once payments-db-1 is ready).

```bash
kubectl wait --for=condition=Ready pod/payments-db-1 --timeout=180s
kubectl run dns -n payments --rm -it --restart=Never --image=busybox:1.36 -- nslookup payments-db.payments.svc.cluster.local.
```

- **Important**: `payments-db-1` is a second, empty database. The query fails with `relation "payments" does not exist`: the table is not even there. A StatefulSet gives identity and disks; it does **not** copy data. Replication is the database's job (or an operator's: lab 8).

```bash
kubectl exec payments-db-1 -- psql -U payments -d payments -c "select count(*) from payments;"
```

- Scale back to 1. The claim `data-payments-db-1` stays, in case you scale up again.

```bash
kubectl scale statefulset payments-db --replicas=1
kubectl get pvc
kubectl delete pvc data-payments-db-1
```

---

## 11 · Projected volumes

- Read [`13-projected.yaml`](13-projected.yaml): one folder from four sources: a ConfigMap, a Secret, the Downward API and a short-lived ServiceAccount token.

```bash
kubectl apply -f 13-projected.yaml
```

- Everything under one path.

```bash
kubectl exec projected-demo -- ls -R /etc/app
```

- Each piece.

```bash
kubectl exec projected-demo -- cat /etc/app/notify/config.yaml
kubectl exec projected-demo -- cat /etc/app/pod/labels; echo
kubectl exec projected-demo -- sh -c 'cut -d. -f2 /etc/app/token | base64 -d 2>/dev/null; echo'
```

- The token says who the Pod is, for which audience, and until when. Lab 6 uses tokens like this.

```bash
kubectl delete pod projected-demo
```

---

## Clean up

- Keep payments-db, its Secret and PVC, and the payments Deployment that uses it: lab 5 puts Services and an Ingress in front of them.

```bash
kubectl get all,pvc -n payments
kubectl get pod -n default
```

---

## Checkpoint

- Which survives a container restart, and which a Pod deletion: the container filesystem, an emptyDir, a PVC?
- Why did `notify-data` stay Pending until the Pod existed?
- `Delete` vs `Retain`: what happened to the PV after you deleted the claim?
- What gives `payments-db-0` its stable DNS name, and what gives it the same disk after a restart?
- Scaling payments-db to 2 did not give you a replicated database. Why not?
