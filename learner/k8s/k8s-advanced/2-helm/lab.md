# Lab 2 · Helm

Starts from lab 1: the cluster, HAProxy Ingress and the voting app installed with plain YAML.

## Concepts

- **Plain YAML hurts** once an app has many services and many environments:
  - the same boilerplate repeated in every service
  - values scattered and repeated (namespace, image tags, options)
  - each environment is a full copy of every file
  - no "installed version", no history, no one-command rollback
- **Helm** = the package manager for Kubernetes (like apt for Ubuntu)
- **Chart** = a package: templates + default values
- **Values** = the settings of a chart; you override them, you do not edit the chart
- **Release** = one installed copy of a chart; **revision** = one version of a release
- **Repository** = where charts are published (https:// or oci://)
- Helm renders templates with values and sends plain YAML to the API server. No Helm server runs in the cluster.
- Values priority, lowest to highest: chart `values.yaml` → `-f file.yaml` → `--set key=value`

## Three kinds of chart

```
                 common              library chart: templates only, installs nothing
         ┌──────┬──┴───┬──────┬──────┐
        vote result worker redis   db  component charts: one service each, its own values
         └──────┴──┬───┴──────┴──────┘
             ┌─────┴─────┐
            uat         prod           environment (umbrella) charts: the 5 services + per-env values
```

- **Library chart** (`type: library`): named templates (`define`) for a Deployment, StatefulSet, Service, PDB, HPA. Written once.
- **Component chart**: one service. Its templates are one line each (`include "common.deployment" .`); its `values.yaml` holds what is special about it.
- **Umbrella chart**: lists the components as **dependencies**, adds what belongs to an environment (the Ingress) and sets values per component.
- A fix in `common` reaches every service in every environment.

## Files

| Path | What |
|---|---|
| [`charts/common/`](charts/common/) | library chart: `_labels.tpl`, `_pod.tpl`, `_deployment.tpl`, `_statefulset.tpl`, `_service.tpl`, `_pdb.tpl`, `_hpa.tpl` |
| [`charts/components/vote/`](charts/components/vote/) | vote: Deployment, Service, HPA, PDB from common + its own ConfigMap (the ballot) |
| [`charts/components/result/`](charts/components/result/) | result: Deployment, Service, PDB |
| [`charts/components/worker/`](charts/components/worker/) | worker: Deployment, PDB |
| [`charts/components/redis/`](charts/components/redis/) | redis: StatefulSet, Services + its own ConfigMap (redis.conf) |
| [`charts/components/db/`](charts/components/db/) | db: StatefulSet, Services + its own Secret |
| [`charts/environments/uat/`](charts/environments/uat/) | UAT: small, `*.uat.example.com` |
| [`charts/environments/prod/`](charts/environments/prod/) | production: bigger, `*.example.com` |

---

## 1 · Install Helm

```bash
curl -fsSL https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-4 | bash
helm version --short
cd ~/k8s-advanced/2-helm
```

---

## 2 · Use a chart: metrics-server

- In lab 1 the vote HPA showed `<unknown>` CPU: no metrics-server. Install it from its chart repository.
- Add the repository and look at the chart:

```bash
helm repo add metrics-server https://kubernetes-sigs.github.io/metrics-server/
helm repo update
helm search repo metrics-server
helm show values metrics-server/metrics-server | grep -A3 "^args"
```

- Every setting has a default. KinD kubelets use self-signed certificates, so we change one, with `--set`:

```bash
helm install metrics-server metrics-server/metrics-server -n kube-system --set args={--kubelet-insecure-tls}
helm list -n kube-system
kubectl rollout status deploy/metrics-server -n kube-system
```

- One command created all of these:

```bash
helm get manifest metrics-server -n kube-system | grep "^kind:"
```

- After about a minute the HPA has numbers:

```bash
kubectl top pods -n voting-app
kubectl get hpa -n voting-app
```

- That is **using** a chart. Now: why would we **write** charts for the voting app?

---

## 3 · Where plain YAML hurts

- **Repeated values.** The namespace is written into every object:

```bash
grep -c "namespace: voting-app" ../1-cluster/app/*.yaml
```

- **Changing one thing touches several places.** To make the ballot Tea vs Coffee you must:
  - edit `OPTION_A`/`OPTION_B` in the ConfigMap in `03-vote.yaml`
  - **and** bump `checksum/config: "v1"` by hand, or the Pods keep the old options

```bash
grep -n "OPTION_\|checksum" ../1-cluster/app/03-vote.yaml
```

- **The same boilerplate five times.** Every service repeats the same security settings, labels, strategy and probes layout:

```bash
grep -c "runAsNonRoot\|readOnlyRootFilesystem\|seccompProfile\|automountServiceAccountToken" ../1-cluster/app/*.yaml
```

- One security fix = five files to edit, and one of them will be forgotten.
- **Environments = copies.** UAT needs fewer Pods and other host names; prod needs more Pods and storage. That means a second folder of 900 lines that slowly drifts apart.
- **No version, no history.** Which version is running? What changed yesterday? Roll back how?

```bash
kubectl get all -n voting-app -l app.kubernetes.io/part-of=voting-app | head -3
```

- Kubernetes only knows objects, not "the voting app, version 3".
- **Leftovers.** Remove the app the plain way:

```bash
cd ../1-cluster
kubectl delete -f app/01-redis.yaml -f app/02-db.yaml -f app/03-vote.yaml -f app/04-worker.yaml -f app/05-result.yaml -f app/06-ingress.yaml
cd ../2-helm
kubectl get pvc -n voting-app
```

- The PVCs (made by the StatefulSets' `volumeClaimTemplates`) are still there. Remove them by hand:

```bash
kubectl delete pvc --all -n voting-app
kubectl delete namespace voting-app
```

- From here on, Helm installs the app: one release per environment.

---

## 4 · The library chart: common

- A library chart has `type: library`:

```bash
cat charts/common/Chart.yaml
ls charts/common/templates
```

- Files starting with `_` hold named templates and render nothing by themselves. Look at one:

```bash
cat charts/common/templates/_deployment.tpl
```

- `define "common.deployment"` names it. Inside, `.` is the chart that **includes** it:
  - `.Chart.Name` = `vote` when vote includes it, `worker` when worker does
  - `.Values` = that chart's values
- The Pod part, shared by Deployments and StatefulSets:

```bash
grep -n "runAsNonRoot\|readOnlyRootFilesystem\|seccomp\|automount\|with \$v" charts/common/templates/_pod.tpl
```

- The security settings from all five files of lab 1 are now written **once**.
- `with $v.command`, `with $v.startupProbe` ...: added only when the service's values have them.
- A library chart cannot be installed:

```bash
helm template test charts/common
```

---

## 5 · A component chart: vote

- vote depends on common:

```bash
cat charts/components/vote/Chart.yaml
```

- Its templates: one line each, plus the ConfigMap only vote has:

```bash
head -n 20 charts/components/vote/templates/*.yaml
```

- Its values: everything special about vote (image, user id, port, command, probes, autoscaling, the ballot):

```bash
cat charts/components/vote/values.yaml
```

- Fetch the dependency: Helm copies `common` into `charts/` and writes `Chart.lock`:

```bash
helm dependency update charts/components/vote
ls charts/components/vote/charts
```

- Render vote alone, without installing:

```bash
helm lint charts/components/vote
helm template vote charts/components/vote | grep "^kind:"
helm template vote charts/components/vote | grep -A2 "securityContext:" | head -6
```

- Change a value, render again: only the output changes.

```bash
helm template vote charts/components/vote --set optionA=Tea | grep OPTION_A
helm template vote charts/components/vote --set optionA=Tea | grep "checksum/config"
helm template vote charts/components/vote | grep "checksum/config"
```

- Different options → different checksum → Pods restart on upgrade, with no manual bump.

---

## 6 · All five components

- Fetch `common` for each component:

```bash
for c in vote result worker redis db; do helm dependency update charts/components/$c; done
```

- How small is each one?

```bash
wc -l charts/components/*/templates/*.yaml | tail -1
wc -l charts/components/*/values.yaml | tail -1
wc -l ../1-cluster/app/0[1-5]*.yaml | tail -1
```

- What each service gets from common:

```bash
for c in vote result worker redis db; do echo "== $c"; helm template $c charts/components/$c | grep "^kind:" | sort | uniq -c; done
```

---

## 7 · Environment charts: uat and prod

- An umbrella chart: dependencies on the five components, one template of its own (the Ingress):

```bash
cat charts/environments/uat/Chart.yaml
cat charts/environments/uat/templates/ingress.yaml
```

- Values under a component's name go to that component:

```bash
cat charts/environments/uat/values.yaml
cat charts/environments/prod/values.yaml
```

- Fetch the components (each comes with its `common` inside):

```bash
helm dependency update charts/environments/uat
helm dependency update charts/environments/prod
ls charts/environments/prod/charts
```

- Compare what each environment would get, without installing:

```bash
helm template uat charts/environments/uat | grep -E "OPTION_A|replicas:|minReplicas|storage:|host:"
helm template prod charts/environments/prod | grep -E "OPTION_A|replicas:|minReplicas|storage:|host:"
```

- One set of templates, two small values files. No copies.
- Each environment gets its own namespace, with Pod Security `restricted` like lab 1:

```bash
for ns in voting-uat voting-prod; do
  kubectl create namespace $ns
  kubectl label namespace $ns pod-security.kubernetes.io/enforce=restricted
done
```

- Install both:

```bash
helm install uat charts/environments/uat -n voting-uat
helm install prod charts/environments/prod -n voting-prod
helm list -A
```

```bash
kubectl get pods -n voting-uat
kubectl get pods -n voting-prod
```

- Wait until all Pods are `1/1 Running`. Add the UAT names to `/etc/hosts` (the prod names are there from lab 1):

```bash
echo "127.0.0.1 vote.uat.example.com result.uat.example.com" | sudo tee -a /etc/hosts
```

- Open both environments:
  - UAT: http://vote.uat.example.com and http://result.uat.example.com: "Cats (UAT)"
  - prod: http://vote.example.com and http://result.example.com
- Same app, two environments, separate data:

```bash
curl -s -X POST -d vote=a http://vote.uat.example.com > /dev/null
kubectl exec -n voting-uat db-0 -- psql -U postgres -c "select count(*) from votes;"
kubectl exec -n voting-prod db-0 -- psql -U postgres -c "select count(*) from votes;"
```

---

## 8 · Upgrade, history, rollback

- New poll in prod. Values for a component go under its name, also with `--set`:

```bash
helm upgrade prod charts/environments/prod -n voting-prod --set vote.optionA=Tea --set vote.optionB=Coffee
kubectl rollout status deploy/vote -n voting-prod
```

- Reload http://vote.example.com: Tea vs Coffee. The vote Pods restarted by themselves (new checksum).
- Every change is a revision:

```bash
helm history prod -n voting-prod
helm get values prod -n voting-prod
```

- Back to revision 1. The rollback is a new revision; history is never rewritten:

```bash
helm rollback prod 1 -n voting-prod
helm history prod -n voting-prod
```

- Rollback restores Kubernetes objects, **not data**: the votes in Postgres stay.
- UAT was not touched: each release has its own history.

```bash
helm history uat -n voting-uat
```

---

## 9 · Change once, everywhere

- A new rule for every service: keep 3 old ReplicaSets instead of 5. One line, in common:

```bash
grep -n revisionHistoryLimit charts/common/templates/_deployment.tpl
sed -i 's/revisionHistoryLimit: 5/revisionHistoryLimit: 3/' charts/common/templates/_deployment.tpl
```

- Refresh the dependencies (components first, then environments), then upgrade both releases:

```bash
for c in vote result worker; do helm dependency update charts/components/$c; done
helm dependency update charts/environments/uat
helm dependency update charts/environments/prod
helm upgrade uat charts/environments/uat -n voting-uat
helm upgrade prod charts/environments/prod -n voting-prod
```

- Every Deployment, in both environments, has the new value:

```bash
kubectl get deploy -A -l app.kubernetes.io/part-of=voting-app -o custom-columns=NS:.metadata.namespace,NAME:.metadata.name,HISTORY:.spec.revisionHistoryLimit
```

- With plain YAML this was 3 files × 2 environments = 6 edits. Here: 1.
- In real life, bump `version` in `common/Chart.yaml` too, and in each chart that depends on it.

---

## 10 · Share the charts

- Package a chart into one file (dependencies included):

```bash
helm package charts/environments/prod
ls *.tgz
```

- Push it to an OCI registry (Harbor, ECR, ACR, GHCR...) and install from there:
  - `helm push voting-prod-0.1.0.tgz oci://<registry>/charts`
  - `helm install prod oci://<registry>/charts/voting-prod --version 0.1.0`
- In real life the library and component charts are published too, and `repository:` points to the registry instead of `file://`.

---

## Keep for the next labs

- Keep **prod** (namespace `voting-prod`): the next labs use it. Remove UAT to save memory:

```bash
helm uninstall uat -n voting-uat
kubectl delete namespace voting-uat
helm list -A
```

---

## Checkpoint

- Library chart, component chart, umbrella chart: what does each contain, and which can be installed?
- In `common.deployment`, what is `.Chart.Name` when vote includes it? And `.Values`?
- Where does UAT's `replicas: 1` for worker come from, and how does it reach the worker chart?
- Why did the vote Pods restart after the Tea/Coffee upgrade?
- After `helm rollback prod 1`, are the votes gone?
- How many files changed for the `revisionHistoryLimit` rule, and how many environments got it?
