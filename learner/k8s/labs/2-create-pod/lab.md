# Lab 2 · Create Pods and workloads

Goal: write Pods by hand and learn everything that goes inside one. Then let workloads own them: ReplicaSet, Deployment (rollouts and rollback), DaemonSet, Job, CronJob.

Builds on: [Lab 1](../1-create-cluster/lab.md) (cluster `payments`, namespace `payments`, default namespace set). This lab starts by building our two images. Next: [Lab 3 · Scheduling](../3-schedule-pod/lab.md).

Time: about 3 hours. Step 0 and parts A–C go with the first half of Deck 2, parts D–F with the second half.

Files are numbered in the order you use them.

---

## Before you start

- Work in this folder.

```bash
cd learner/k8s/labs/2-create-pod
```

- Check the cluster and the default namespace (`payments`).

```bash
kubectl get nodes
kubectl config view --minify -o jsonpath='{..namespace}'; echo
```

- The `payments` namespace exists and is still empty.

```bash
kubectl get all
```

- Keep a second terminal open for watches. Most steps say what to watch.

---

## 0 · Build the lab images and load them into the nodes

- The two lab apps are in [`learner/k8s/apps`](../../apps): `notify` (Node) and `payments` (Spring Boot). Both are built inside Docker, so you need no Java or Node on the VM.
- Build notify 1.0 and 1.1 from this folder: same code, a different version label. You roll from 1.0 to 1.1 in Part F.

```bash
docker build -t notify:1.0 --build-arg APP_VERSION=1.0 ../../apps/notify
docker build -t notify:1.1 --build-arg APP_VERSION=1.1 ../../apps/notify
```

- Build payments 2.4 and 2.5. The first build downloads Maven dependencies: a few minutes.

```bash
docker build -t payments:2.4 --build-arg APP_VERSION=2.4 ../../apps/payments
docker build -t payments:2.5 --build-arg APP_VERSION=2.5 ../../apps/payments
```

- The images are in the VM's Docker.

```bash
docker images | grep -E "notify|payments"
```

- The nodes cannot see them: each node has its own containerd. `kind load` copies the images into every node.

```bash
kind load docker-image notify:1.0 notify:1.1 payments:2.4 payments:2.5 --name payments
```

- Check one node.

```bash
docker exec payments-worker crictl images | grep -E "notify|payments"
```

---

# Part A · The Pod

## A1 · The smallest Pod

- Read [`01-pod-hello.yaml`](01-pod-hello.yaml): four top-level keys, one container.
- `-n default` overrides the namespace for these small demo Pods, so `payments` stays clean.

```bash
kubectl apply -f 01-pod-hello.yaml -n default
```

- Watch it go from `ContainerCreating` (pulling nginx from Docker Hub) to `Running`.

```bash
kubectl get pod hello -n default -w
```

- `-o wide` adds the Pod IP and the node.

```bash
kubectl get pod hello -n default -o wide
```

- The whole object as the cluster stores it: your four keys, plus defaults and a `status` section.

```bash
kubectl get pod hello -n default -o yaml | less
```

- Pick out single fields with JSONPath.

```bash
kubectl get pod hello -n default -o jsonpath='{.status.podIP}{"  "}{.spec.nodeName}{"  "}{.status.phase}{"\n"}'
```

- describe: a readable summary and, at the end, the events.

```bash
kubectl describe pod hello -n default
```

## A2 · Talk to the Pod

- Port-forward your laptop's 9000 to the Pod's port 80. It runs until Ctrl+C.

```bash
kubectl port-forward pod/hello 9000:80 -n default
```

- In the second terminal: the nginx welcome page.

```bash
curl -s localhost:9000 | grep title
```

- A shell inside the container, like `docker exec`.

```bash
kubectl exec -it hello -n default -- sh
```

- Inside: hostname is the Pod name; the IP is the Pod IP. Then `exit`.

```bash
hostname; ip addr show eth0 | grep inet; exit
```

- Pod IPs work from anywhere in the cluster. Run a throwaway Pod that calls hello by IP (use the IP from A1).

```bash
kubectl run tmp -n default --rm -it --image=busybox:1.36 --restart=Never -- wget -qO- <hello-pod-ip> | grep title
```

## A3 · Our own image: notify as a Pod

- Read [`02-pod-notify.yaml`](02-pod-notify.yaml): a local image, so `imagePullPolicy: IfNotPresent`; a named port.

```bash
kubectl apply -f 02-pod-notify.yaml
```

- Events say the image was "already present on machine": thanks to `kind load`.

```bash
kubectl describe pod notify | tail -5
```

- The app's log.

```bash
kubectl logs notify
```

- Call its endpoints from inside the Pod.

```bash
kubectl exec notify -- wget -qO- localhost:8080/
kubectl exec notify -- wget -qO- localhost:8080/health
```

- Send an SMS, then read the log line it wrote. `-f` follows the log (Ctrl+C to stop).

```bash
kubectl exec notify -- wget -qO- --post-data '{"to":"+91-9000000001","text":"Paid 500"}' localhost:8080/send
kubectl logs notify -f
```

## A4 · command and args

- Read [`03-pod-command-args.yaml`](03-pod-command-args.yaml): `command` replaces ENTRYPOINT, `args` replaces CMD.

```bash
kubectl apply -f 03-pod-command-args.yaml -n default
```

- It counts down and stops: STATUS `Completed`, because `restartPolicy: Never`.

```bash
kubectl get pod countdown -n default -w
```

- Its logs stay readable after it finished.

```bash
kubectl logs countdown -n default
```

## A5 · Labels and selectors

- Labels are how everything in Kubernetes finds Pods. Show them.

```bash
kubectl get pods --show-labels
```

- Filter by label: equality, then set-based.

```bash
kubectl get pods -l app=notify
kubectl get pods -l 'tier in (backend,frontend)'
```

- Add and change labels on a live Pod.

```bash
kubectl label pod notify version=1.0
kubectl label pod notify tier=api --overwrite
kubectl get pods -L app,tier,version
```

- Annotations hold notes for people and tools, not for selecting.

```bash
kubectl annotate pod notify owner="payments-team"
kubectl get pod notify -o jsonpath='{.metadata.annotations}'; echo
```

---

# Part B · Pod lifecycle

## B1 · restartPolicy

- Read [`04-restart-policy.yaml`](04-restart-policy.yaml): three Pods, the same command that exits 1 after 3 seconds.

```bash
kubectl apply -f 04-restart-policy.yaml -n default
```

- Watch for a minute:
  - `fail-always` and `fail-onfailure` restart, then go into `CrashLoopBackOff`.
  - `fail-never` stays `Error` with 0 restarts.

```bash
kubectl get pods -n default -l '!app' -w
```

- The waits grow: 10 s, 20 s, 40 s… up to 5 minutes. describe shows `Back-off restarting failed container`.

```bash
kubectl describe pod fail-always -n default | grep -A3 -E "Last State|Back-off"
```

- The logs of the run that died, not the current one.

```bash
kubectl logs fail-always -n default --previous
```

- The exit code of the last run.

```bash
kubectl get pod fail-always -n default -o jsonpath='{.status.containerStatuses[0].lastState.terminated.exitCode}'; echo
```

- Clean up.

```bash
kubectl delete -f 04-restart-policy.yaml -n default
```

## B2 · A broken image

- Read [`05-broken-image.yaml`](05-broken-image.yaml): `notify:9.9` exists nowhere.

```bash
kubectl apply -f 05-broken-image.yaml
```

- `ErrImagePull`, then `ImagePullBackOff`: the kubelet retries with growing waits.

```bash
kubectl get pod broken-image -w
```

- describe says exactly why.

```bash
kubectl describe pod broken-image | tail -6
```

- Fix: change the image on the live Pod (image is one of the few Pod fields you may change).

```bash
kubectl set image pod/broken-image notify=notify:1.0
kubectl get pod broken-image
```

- Clean up.

```bash
kubectl delete pod broken-image
```

## B3 · Graceful shutdown

- In the second terminal, follow notify's log.

```bash
kubectl logs notify -f
```

- Delete the Pod and time it. notify handles SIGTERM, so it stops in about a second, not 30.

```bash
time kubectl delete pod notify
```

- In the log: `SIGTERM received: finishing in-flight requests`, then `bye`.

- Compare: busybox `sleep` as PID 1 ignores SIGTERM, so it waits the full grace period. Shorten it to 5 s to see.

```bash
kubectl run sleeper -n default --image=busybox:1.36 -- sleep 3600
time kubectl delete pod sleeper -n default --grace-period=5
```

---

# Part C · Several containers, config, probes, resources

## C1 · Two containers share one network

- Read [`06-pod-shared-network.yaml`](06-pod-shared-network.yaml): nginx plus a client that calls `localhost:80`.

```bash
kubectl apply -f 06-pod-shared-network.yaml -n default
```

- READY 2/2: two containers.

```bash
kubectl get pod shared-net -n default
```

- The client reaches nginx over localhost: they share one network namespace.

```bash
kubectl logs shared-net -n default -c client --tail 3
```

- Both see the same IP.

```bash
kubectl exec shared-net -n default -c client -- ip addr show eth0 | grep inet
kubectl get pod shared-net -n default -o jsonpath='{.status.podIP}'; echo
```

- The pause container holds that namespace. On the node it shows as a Pod sandbox.

```bash
NODE=$(kubectl get pod shared-net -n default -o jsonpath='{.spec.nodeName}')
docker exec $NODE crictl pods --name shared-net
```

## C2 · A sidecar

- Read [`07-pod-sidecar.yaml`](07-pod-sidecar.yaml): the app writes a log file; the sidecar reads it from a shared `emptyDir` volume.
- The sidecar is an init container with `restartPolicy: Always`: a native sidecar.

```bash
kubectl apply -f 07-pod-sidecar.yaml
```

- 2/2 ready: the sidecar keeps running next to the app.

```bash
kubectl get pod notify-with-sidecar
```

- The sidecar "ships" the lines the app wrote.

```bash
kubectl logs notify-with-sidecar -c log-shipper -f
```

- describe lists it under Init Containers, yet it is running.

```bash
kubectl describe pod notify-with-sidecar | grep -A4 "Init Containers"
```

## C3 · Init containers

- Read [`08-pod-init.yaml`](08-pod-init.yaml): wait for `http://notify:8080`, then a setup step, then payments.

```bash
kubectl apply -f 08-pod-init.yaml
```

- Stuck at `Init:0/2`: there is no `notify` name in the cluster yet.

```bash
kubectl get pod payments-init-demo
```

- The init container's logs say so.

```bash
kubectl logs payments-init-demo -c wait-for-notify --tail 3
```

- Give it what it waits for: a notify Pod and a Service named notify (lab 5 explains Services).

```bash
kubectl apply -f 02-pod-notify.yaml -f 18-service-notify.yaml
```

- Watch: `Init:1/2`, `PodInitializing`, then `Running`.

```bash
kubectl get pod payments-init-demo -w
```

- Clean up: the bare notify Pod must go before Part E, because it carries the same label as the Deployment.

```bash
kubectl delete pod payments-init-demo notify
```

## C4 · ConfigMap and Secret

- Read [`09-configmap.yaml`](09-configmap.yaml) and [`10-secret.yaml`](10-secret.yaml).

```bash
kubectl apply -f 09-configmap.yaml -f 10-secret.yaml
```

- The ConfigMap is readable; the Secret's values are hidden from describe.

```bash
kubectl describe configmap notify-config
kubectl describe secret notify-secret
```

- But only hidden, not encrypted: base64 is one command away.

```bash
kubectl get secret notify-secret -o jsonpath='{.data.SMS_API_KEY}' | base64 -d; echo
```

- The same objects from the command line, as YAML, without creating them.

```bash
kubectl create configmap demo --from-literal=LOG_LEVEL=info --from-file=config.yaml=09-configmap.yaml --dry-run=client -o yaml | head -12
kubectl create secret generic demo --from-literal=SMS_API_KEY=abc --dry-run=client -o yaml
```

- Read [`11-pod-config.yaml`](11-pod-config.yaml): `envFrom`, a `secretKeyRef`, the Downward API and a file mount.

```bash
kubectl apply -f 11-pod-config.yaml
```

- notify reports what it received.

```bash
kubectl exec notify-config-demo -- wget -qO- localhost:8080/config
```

- The variables, including the Pod's own name and node.

```bash
kubectl exec notify-config-demo -- env | grep -E "LOG_LEVEL|SMS_|POD_NAME|NODE_NAME"
```

- The mounted file.

```bash
kubectl exec notify-config-demo -- cat /etc/notify/config.yaml
```

- Change the ConfigMap: sender PAYBANK → PAYBANK2, and LOG_LEVEL info → debug.

```bash
kubectl edit configmap notify-config
```

- Wait about a minute: the **file** updates; the **variable** does not (variables are read at start).

```bash
kubectl exec notify-config-demo -- cat /etc/notify/config.yaml
kubectl exec notify-config-demo -- printenv LOG_LEVEL
```

- Put the original back.

```bash
kubectl apply -f 09-configmap.yaml
```

- A missing ConfigMap stops the container from starting. Try it.

```bash
kubectl run nocfg --image=notify:1.0 --overrides='{"spec":{"containers":[{"name":"nocfg","image":"notify:1.0","envFrom":[{"configMapRef":{"name":"does-not-exist"}}]}]}}'
kubectl get pod nocfg
kubectl delete pod nocfg
```

## C5 · Probes

- Read [`12-pod-probes.yaml`](12-pod-probes.yaml): notify pretends to need 20 s to start.

```bash
kubectl apply -f 12-pod-probes.yaml
```

- Watch: `Running` but `0/1` for about 20 s, then `1/1`. During that time `/health` answers 503 (starting). RESTARTS stays 0: the startup probe gave it time, and liveness only began once it passed.

```bash
kubectl get pod notify-probes -w
```

- The probe failures are recorded as events.

```bash
kubectl describe pod notify-probes | grep -E "Startup|Liveness|Readiness|Unhealthy"
```

- **Readiness**: tell notify it cannot serve. It turns 0/1 and is not restarted.

```bash
kubectl exec notify-probes -- wget -qO- --post-data '' localhost:8080/admin/unready
kubectl get pod notify-probes -w
```

- Make it ready again.

```bash
kubectl exec notify-probes -- wget -qO- --post-data '' localhost:8080/admin/ready
```

- **Liveness**: make `/health` fail. After 3 failures (15 s) the kubelet restarts the container: RESTARTS 1.

```bash
kubectl exec notify-probes -- wget -qO- --post-data '' localhost:8080/admin/break
kubectl get pod notify-probes -w
```

- The reason.

```bash
kubectl describe pod notify-probes | grep -E "Liveness probe failed|Killing"
```

- The restart gave a fresh process: `/health` works again on its own.

## C6 · Resources

- Read [`13-pod-resources.yaml`](13-pod-resources.yaml): requests 100m CPU and 64Mi; a 128Mi memory limit.

```bash
kubectl apply -f 13-pod-resources.yaml
```

- The QoS class follows from those numbers.

```bash
kubectl get pod notify-resources -o jsonpath='{.status.qosClass}'; echo
```

- The node keeps a tally of requests: see "Allocated resources".

```bash
NODE=$(kubectl get pod notify-resources -o jsonpath='{.spec.nodeName}')
kubectl describe node $NODE | grep -A8 "Allocated resources"
```

- Read [`14-pod-oom.yaml`](14-pod-oom.yaml): asks for 150 MiB inside a 100 MiB limit.

```bash
kubectl apply -f 14-pod-oom.yaml -n default
```

- STATUS `OOMKilled`.

```bash
kubectl get pod memory-hog -n default -w
```

- Exit code 137 = 128 + 9 (SIGKILL from the kernel).

```bash
kubectl describe pod memory-hog -n default | grep -E "Reason|Exit Code|memory"
```

- Read [`15-pod-qos.yaml`](15-pod-qos.yaml): one Pod per QoS class.

```bash
kubectl apply -f 15-pod-qos.yaml -n default
kubectl get pods -n default -o custom-columns=NAME:.metadata.name,QOS:.status.qosClass | grep qos
```

- Clean up the default namespace and the payments demo Pods.

```bash
kubectl delete pod --all -n default
kubectl delete pod notify-with-sidecar notify-config-demo notify-probes notify-resources
```

---

# Part D · Why bare Pods are not enough

## D1 · Nobody brings a bare Pod back

- Create the bare notify Pod again and delete it.

```bash
kubectl apply -f 02-pod-notify.yaml
kubectl delete pod notify
kubectl get pods
```

- Gone for good: no owner.

```bash
kubectl apply -f 02-pod-notify.yaml
kubectl get pod notify -o jsonpath='{.metadata.ownerReferences}'; echo
kubectl delete pod notify
```

## D2 · A ReplicaSet keeps a count

- Read [`16-replicaset.yaml`](16-replicaset.yaml): `traefik/whoami`, a tiny server that replies with its own name.

```bash
kubectl apply -f 16-replicaset.yaml -n default
kubectl get rs,pods -n default -l app=whoami
```

- Each Pod has an owner now.

```bash
kubectl get pods -n default -l app=whoami -o jsonpath='{range .items[*]}{.metadata.name}{" owned by "}{.metadata.ownerReferences[0].kind}/{.metadata.ownerReferences[0].name}{"\n"}{end}'
```

- Delete one: a new one appears.

```bash
kubectl delete pod -n default $(kubectl get pods -n default -l app=whoami -o name | head -1 | cut -d/ -f2)
kubectl get pods -n default -l app=whoami
```

- Take a label off a Pod: the ReplicaSet no longer counts it and makes a replacement. Now there are four Pods.

```bash
P=$(kubectl get pods -n default -l app=whoami -o name | head -1)
kubectl label $P -n default app-
kubectl get pods -n default --show-labels
```

- Put the label back: four is one too many, so the ReplicaSet deletes one.

```bash
kubectl label $P -n default app=whoami
kubectl get pods -n default -l app=whoami
```

- Change the image in the ReplicaSet: existing Pods are **not** updated. This is why we use Deployments.

```bash
kubectl set image rs/whoami whoami=traefik/whoami:v1.11 -n default
kubectl get pods -n default -l app=whoami -o jsonpath='{range .items[*]}{.spec.containers[0].image}{"\n"}{end}'
```

- Clean up.

```bash
kubectl delete -f 16-replicaset.yaml -n default
```

---

# Part E · Deployments

## E1 · notify as a Deployment

- Read [`17-deployment-notify.yaml`](17-deployment-notify.yaml): replicas, strategy, selector, and a Pod template with config, probes and resources.
- `notify-config`, `notify-secret` and the `notify` Service are already there from Part C.

```bash
kubectl apply -f 17-deployment-notify.yaml
```

- Watch the rollout: each Pod becomes ready after its 5 s start plus `minReadySeconds`.

```bash
kubectl rollout status deploy/notify
```

- Three levels of objects.

```bash
kubectl get deploy,rs,pods -l app=notify
```

- The ReplicaSet name and every Pod carry the `pod-template-hash`.

```bash
kubectl get pods -l app=notify -L pod-template-hash
```

- The Service now finds the three ready Pods (its endpoints).

```bash
kubectl get endpointslices -l kubernetes.io/service-name=notify
```

## E2 · payments calls notify

- Read [`19-deployment-payments.yaml`](19-deployment-payments.yaml): Spring Boot, so a longer startup budget and actuator health endpoints.

```bash
kubectl apply -f 19-deployment-payments.yaml
kubectl rollout status deploy/payments
```

- Make a payment from inside a payments Pod. The reply names the notify Pod that sent the SMS.

```bash
kubectl exec deploy/payments -- wget -qO- --header 'Content-Type: application/json' --post-data '{"to":"ACC-1001","amount":500}' localhost:8080/payments; echo
```

- Run it a few times: different notify Pods answer.

```bash
for i in 1 2 3 4 5; do kubectl exec deploy/payments -- wget -qO- --header 'Content-Type: application/json' --post-data '{"to":"ACC-1001","amount":10}' localhost:8080/payments | grep -o '"notifyPod":"[^"]*"'; done
```

## E3 · Scale, the declarative way

- Change `replicas: 3` to `replicas: 5` in `17-deployment-notify.yaml`, then apply.

```bash
kubectl apply -f 17-deployment-notify.yaml
kubectl get pods -l app=notify
```

- The imperative way works too, but the next apply puts the file's number back.

```bash
kubectl scale deploy/notify --replicas=2
kubectl apply -f 17-deployment-notify.yaml
kubectl get deploy notify
```

- Set the file back to `replicas: 3` and apply.

```bash
kubectl apply -f 17-deployment-notify.yaml
```

## E4 · Self-healing at Deployment level

- Delete all notify Pods at once.

```bash
kubectl delete pods -l app=notify
kubectl get pods -l app=notify -w
```

- New Pods appear at once; READY follows as each one passes its probes.

- Now lose a whole node. Note which node each notify Pod is on.

```bash
kubectl get pods -l app=notify -o wide
```

- Stop the node container `payments-worker2`: to Kubernetes, the machine has lost power.

```bash
docker stop payments-worker2
```

- Within about a minute the node turns `NotReady`.

```bash
kubectl get nodes -w
```

- Its notify Pods still show as Running for a while. After about 5 minutes (the default toleration for unreachable nodes) they turn `Terminating` and replacements start on the other workers.

```bash
kubectl get pods -l app=notify -o wide -w
```

- Bring the node back. It returns to `Ready`, but running Pods are **not** moved back: the scheduler only places new Pods.

```bash
docker start payments-worker2
kubectl get nodes
kubectl get pods -l app=notify -o wide
```

---

# Part F · Rolling updates and other workloads

## F1 · Roll forward to 1.1

- In the second terminal, watch the ReplicaSets trade Pods.

```bash
kubectl get rs -l app=notify -w
```

- Change `image: notify:1.0` to `image: notify:1.1` in `17-deployment-notify.yaml`, apply, and record why.

```bash
kubectl apply -f 17-deployment-notify.yaml
kubectl annotate deploy/notify kubernetes.io/change-cause="notify 1.1" --overwrite
kubectl rollout status deploy/notify
```

- Two ReplicaSets: the new one has 3, the old one 0 (kept for rollback).

```bash
kubectl get rs -l app=notify
```

- Every notify answer now says version 1.1.

```bash
kubectl exec deploy/payments -- wget -qO- http://notify:8080/
```

- History.

```bash
kubectl rollout history deploy/notify
```

## F2 · A broken rollout

- Change the image to `notify:9.9` (does not exist), apply, record.

```bash
kubectl apply -f 17-deployment-notify.yaml
kubectl annotate deploy/notify kubernetes.io/change-cause="notify 9.9 (typo)" --overwrite
```

- One new Pod is stuck in `ImagePullBackOff`; all three 1.1 Pods keep running: `maxUnavailable: 0`.

```bash
kubectl get pods -l app=notify
```

- rollout status waits; payments still works.

```bash
kubectl rollout status deploy/notify --timeout=20s
kubectl exec deploy/payments -- wget -qO- http://notify:8080/
```

- After 10 minutes (`progressDeadlineSeconds`), the condition says the rollout has stopped. See the conditions now.

```bash
kubectl get deploy notify -o jsonpath='{range .status.conditions[*]}{.type}={.status} {.reason}{"\n"}{end}'
```

## F3 · Roll back

- Undo goes back to the previous revision.

```bash
kubectl rollout undo deploy/notify
kubectl rollout status deploy/notify
kubectl get pods -l app=notify
```

- Or to a numbered revision.

```bash
kubectl rollout history deploy/notify
kubectl rollout undo deploy/notify --to-revision=<n>
```

- The file still says 9.9: fix it to `notify:1.1` and apply, so Git and the cluster agree.

```bash
kubectl apply -f 17-deployment-notify.yaml
```

## F4 · Restart and pause

- Restart every Pod with a rolling update, for example after changing a ConfigMap used as variables.

```bash
kubectl rollout restart deploy/notify
kubectl rollout status deploy/notify
```

- Pause a Deployment, make several changes, then roll them out as one.

```bash
kubectl rollout pause deploy/notify
kubectl set env deploy/notify LOG_LEVEL=debug
kubectl set resources deploy/notify -c notify --limits=memory=160Mi
kubectl rollout resume deploy/notify
kubectl rollout status deploy/notify
```

- Put the file's version back.

```bash
kubectl apply -f 17-deployment-notify.yaml
```

## F5 · DaemonSet

- Read [`20-daemonset.yaml`](20-daemonset.yaml): no `replicas`, a toleration for the control plane.

```bash
kubectl apply -f 20-daemonset.yaml -n default
```

- One Pod per node, four nodes.

```bash
kubectl get ds,pods -n default -l app=node-agent -o wide
```

- Each one knows its node.

```bash
kubectl logs -n default -l app=node-agent --prefix --tail 1
```

- The cluster's own DaemonSets.

```bash
kubectl get ds -n kube-system
```

## F6 · Jobs

- Read [`21-job.yaml`](21-job.yaml): 6 completions, 2 at a time.

```bash
kubectl apply -f 21-job.yaml -n default
```

- Pods run two by two until 6 have succeeded.

```bash
kubectl get pods -n default -l job-name=settle-batches -w
```

- Complete 6/6, and the logs of all of them.

```bash
kubectl get job settle-batches -n default
kubectl logs -n default -l job-name=settle-batches --prefix
```

- Read [`22-job-failing.yaml`](22-job-failing.yaml): fails every time, `backoffLimit: 2`.

```bash
kubectl apply -f 22-job-failing.yaml -n default
```

- Three Pods (1 + 2 retries), then the Job is `Failed`.

```bash
kubectl get job,pods -n default -l job-name=always-fails
kubectl describe job always-fails -n default | grep -E "Pods Statuses|BackoffLimitExceeded"
```

## F7 · CronJob

- Read [`23-cronjob.yaml`](23-cronjob.yaml): every minute, in India time, never overlapping.

```bash
kubectl apply -f 23-cronjob.yaml -n default
```

- Within a minute a Job appears; every minute another one. Only 3 successful Jobs are kept.

```bash
kubectl get cronjob,jobs -n default -w
```

- Run it once now, by hand.

```bash
kubectl create job manual-report --from=cronjob/settlement-report -n default
kubectl logs -n default job/manual-report
```

- Suspend it.

```bash
kubectl patch cronjob settlement-report -n default -p '{"spec":{"suspend":true}}'
```

---

## Clean up

- Remove the demos from `default`. Keep notify, payments, the ConfigMap, the Secret and the Service in `payments`: lab 3 uses them.

```bash
kubectl delete ds,job,cronjob --all -n default
kubectl get all -n payments
```

---

## Checkpoint

- What is the difference between `fail-onfailure` and `fail-never` after a crash, and who retries in each case?
- In C4, why did the mounted file change but `LOG_LEVEL` did not?
- In C5, which probe failing made RESTARTS go up, and which made READY go to 0/1?
- Why did changing the image of the ReplicaSet in D2 not change the running Pods?
- In E4, why did the Pods of the stopped node take about five minutes to be replaced, and why did they not move back?
- Why did notify need `kind load` when `docker images` already listed notify:1.0?
- In F2, which two settings kept users safe from notify:9.9?
- Pick the workload: a log agent on every node; a nightly report; a database migration before a release; the notify API.
