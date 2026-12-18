# Lab 5 · CRDs and Operators

Extend the Kubernetes API with our own type, write a tiny controller for it, then let real operators run Postgres and TLS certificates for the voting app.

## Concepts

**Kubernetes is a set of controllers**
- every controller runs the same **reconcile loop**:

```
        ┌──────────────────────────────────────────────┐
        ▼                                              │
  watch desired state (spec) ──► compare with actual ──► act to close the gap ──► report (status)
```

- Deployment controller, ReplicaSet controller, Endpoints controller, node controller...: all loops, all in `kube-controller-manager`
- **level-triggered**: the loop looks at the state now, not at events; a missed event is fixed on the next pass
- **spec** = what you want (written by you), **status** = what is (written by the controller)

**CRD and CR**
- **CRD** (CustomResourceDefinition) = a new resource type in the API: name, group, version, schema
- **CR** (Custom Resource) = one object of that type
- the API server stores, validates and serves CRs like built-in objects: `kubectl get`, RBAC, `-o yaml`, watch
- **a CRD alone does nothing**: it is data until a controller acts on it

**Operator = CRD + controller + operational knowledge**
- captures what a human operator does: install, configure, upgrade, back up, fail over, scale
- the way to run stateful software (databases, queues, monitoring) on Kubernetes
- examples: CloudNativePG and Zalando (Postgres), Strimzi (Kafka), Prometheus Operator, cert-manager, the Tigera operator (Calico, lab 3)
- built with **kubebuilder** or **Operator SDK** (Go), or Kopf (Python); found on OperatorHub.io and Artifact Hub

**Capability levels** (Operator Framework)

| Level | Name | Does |
|---|---|---|
| 1 | Basic install | installs the software |
| 2 | Seamless upgrades | upgrades it |
| 3 | Full lifecycle | backup, restore, failover |
| 4 | Deep insights | metrics, alerts |
| 5 | Auto pilot | tunes and heals itself |

## Files

| File | What |
|---|---|
| [`01-poll-crd.yaml`](01-poll-crd.yaml) | CRD: new type `Poll` (question, optionA, optionB) |
| [`02-poll.yaml`](02-poll.yaml) | a Poll object |
| [`03-bad-poll.yaml`](03-bad-poll.yaml) | a Poll that breaks the schema |
| [`04-poll-controller.yaml`](04-poll-controller.yaml) | a tiny controller: ServiceAccount, Role, script, Deployment |
| [`05-pg-superuser.yaml`](05-pg-superuser.yaml) | Postgres superuser Secret (postgres/postgres, like the app expects) |
| [`06-pg-cluster.yaml`](06-pg-cluster.yaml) | CloudNativePG `Cluster`: 3 Postgres instances |
| [`07-netpol-pg.yaml`](07-netpol-pg.yaml) | NetworkPolicy for the new Postgres Pods |
| [`08-db-service.yaml`](08-db-service.yaml) | Service `db` → the operator's primary |
| [`09-cert-manager-ca.yaml`](09-cert-manager-ca.yaml) | cert-manager: a lab CA and an Issuer |
| [`10-vote-certificate.yaml`](10-vote-certificate.yaml) | Certificate for vote/result: issued and renewed automatically |

---

## 1 · Controllers you already use

```bash
cd ~/k8s-advanced/5-operators
kubectl config use-context kind-voting
kubectl get pods -n voting-prod -l app=vote
```

- In a second terminal, watch the events:

```bash
kubectl get events -n voting-prod -w
```

- Delete one vote Pod:

```bash
kubectl delete pod -n voting-prod $(kubectl get pod -n voting-prod -l app=vote -o jsonpath='{.items[0].metadata.name}')
kubectl get pods -n voting-prod -l app=vote
```

- The events show the loop: the ReplicaSet controller sees 2 Pods where 3 are wanted (`SuccessfulCreate`), the scheduler places the new one, the kubelet starts it.
- Nobody told it "a Pod was deleted, make another". It compares **desired** (`spec.replicas`) with **actual** and acts:

```bash
kubectl get rs -n voting-prod -l app=vote -o custom-columns=NAME:.metadata.name,DESIRED:.spec.replicas,READY:.status.readyReplicas
```

- The controllers live in `kube-controller-manager`:

```bash
kubectl get pods -n kube-system -l component=kube-controller-manager
```

- Stop the events watch (Ctrl+C).

---

## 2 · A new type: the Poll CRD

- Read [`01-poll-crd.yaml`](01-poll-crd.yaml):
  - group `voting.example.com`, version `v1`, kind `Poll`, short name `pl`
  - schema: `question`, `optionA`, `optionB` required; options at most 20 characters
  - `status` subresource: users write spec, controllers write status
  - printer columns for `kubectl get`

```bash
kubectl get polls -n voting-prod
kubectl apply -f 01-poll-crd.yaml
kubectl get crd polls.voting.example.com
kubectl api-resources --api-group=voting.example.com
```

- Before: `the server doesn't have a resource type "polls"`. After: a new API, served by the same API server.

```bash
kubectl explain poll.spec
```

- Create a Poll ([`02-poll.yaml`](02-poll.yaml)):

```bash
kubectl apply -f 02-poll.yaml
kubectl get polls -n voting-prod
kubectl get pl -n voting-prod -o yaml
```

- The schema is enforced by the API server. Read [`03-bad-poll.yaml`](03-bad-poll.yaml), then:

```bash
kubectl apply -f 03-bad-poll.yaml
```

- Rejected, with each broken rule listed.
- Polls get everything built-in objects get: RBAC, watch, `kubectl edit`, stored in etcd:

```bash
kubectl auth can-i list polls -n voting-prod --as dev1
```

- Now change the Poll:

```bash
kubectl patch poll current -n voting-prod --type merge -p '{"spec":{"optionA":"Tea","optionB":"Coffee"}}'
kubectl get polls -n voting-prod
curl -s http://vote.example.com | grep -o "Cats\|Dogs\|Tea\|Coffee" | sort -u
```

- The Poll says Tea/Coffee, the page still says Cats/Dogs, and `APPLIED` is empty: **a CRD alone does nothing**. Nobody acts on it yet.

---

## 3 · A controller for Poll

- Read [`04-poll-controller.yaml`](04-poll-controller.yaml):
  - **ServiceAccount + Role**: read Polls, write their status, patch only `vote-config` and only `deployment/vote` (least privilege, lab 4)
  - **the script**, every 5 seconds: read desired (`spec`), read actual (`vote-config`), fix the difference, write `status`
  - a **Deployment** with one replica, hardened to pass Pod Security `restricted`
- It is a shell loop so you can read it; real controllers use watches, caching and leader election, written in Go with kubebuilder.

```bash
kubectl apply -f 04-poll-controller.yaml
kubectl rollout status deploy/poll-controller -n voting-prod
```

- In a second terminal, follow its log:

```bash
kubectl logs -n voting-prod deploy/poll-controller -f
```

- It found the difference at once (Tea/Coffee wanted, Cats/Dogs actual) and fixed it:

```bash
kubectl get polls -n voting-prod
kubectl rollout status deploy/vote -n voting-prod
curl -s http://vote.example.com | grep -o "Cats\|Dogs\|Tea\|Coffee" | sort -u
```

- `APPLIED` is filled in by the controller (status). The page shows Tea vs Coffee.
- Change the desired state again: one line, and the loop does the rest:

```bash
kubectl patch poll current -n voting-prod --type merge -p '{"spec":{"optionA":"Mountains","optionB":"Beach"}}'
sleep 15
kubectl get polls -n voting-prod
```

- **Drift**: someone changes the ConfigMap by hand. The loop puts it back:

```bash
kubectl patch configmap vote-config -n voting-prod --type merge -p '{"data":{"OPTION_A":"Hacked"}}'
sleep 10
kubectl get configmap vote-config -n voting-prod -o jsonpath='{.data.OPTION_A}'; echo
```

- Back to `Mountains`: the controller is **level-triggered**: it does not care how the gap appeared, only that it exists.
- One lesson more: Helm also owns `vote-config`. A `helm upgrade` would write Cats/Dogs back, then the controller would change it again. **Every field needs one owner.** Here the controller owns the options from now on.
- That is the whole operator idea, in small: **a new type + a loop that makes reality match it**.
- Stop the log (Ctrl+C). Remove the controller and the CRD (deleting a CRD deletes all its objects):

```bash
kubectl delete -f 04-poll-controller.yaml
kubectl delete -f 01-poll-crd.yaml
```

---

## 4 · A real operator: CloudNativePG

- Our db today is one StatefulSet Pod: no replica, no failover, no backups. Running Postgres well needs a DBA's knowledge; an **operator** carries it.
- Install the CloudNativePG operator: CRDs + the controller in namespace `cnpg-system`:

```bash
kubectl apply --server-side -f https://github.com/cloudnative-pg/cloudnative-pg/releases/download/v1.31.0/cnpg-1.31.0.yaml
kubectl rollout status deployment/cnpg-controller-manager -n cnpg-system
kubectl get crd | grep cnpg.io
```

- New types: `Cluster`, `Backup`, `ScheduledBackup`, `Pooler`, `Database` ... the vocabulary of a Postgres DBA, now in the Kubernetes API.
- Read [`05-pg-superuser.yaml`](05-pg-superuser.yaml) and [`06-pg-cluster.yaml`](06-pg-cluster.yaml): **one object** asks for 3 Postgres instances with storage, an app database and a superuser.
- Lab 4's default-deny would block the new Pods. Read [`07-netpol-pg.yaml`](07-netpol-pg.yaml) (replication between instances, the operator, worker and result), and apply all three:

```bash
kubectl apply -f 05-pg-superuser.yaml -f 07-netpol-pg.yaml -f 06-pg-cluster.yaml
kubectl get pods -n voting-prod -l cnpg.io/cluster=pg -w
```

- Watch the operator work, Ctrl+C when 3 Pods are `1/1 Running` (3–4 minutes):
  - `pg-1-initdb`: a Job creates the database
  - `pg-1`: the primary
  - `pg-2-join`, `pg-3-join`: Jobs clone the primary into each replica
  - `pg-2`, `pg-3`: streaming replicas
- If Pods are rejected by Pod Security, see what failed with `kubectl get events -n voting-prod | grep -i forbidden`.
- What the operator made from one object:

```bash
kubectl get cluster pg -n voting-prod
kubectl get pods,pvc,svc,secrets -n voting-prod -l cnpg.io/cluster=pg
```

- Services:
  - `pg-rw`: always the **primary** (writes)
  - `pg-ro`: the replicas (reads)
  - `pg-r`: any instance
- Which Pod is the primary?

```bash
kubectl get pods -n voting-prod -l cnpg.io/cluster=pg -L cnpg.io/instanceRole
kubectl get cluster pg -n voting-prod -o jsonpath='{.status.currentPrimary}'; echo
```

---

## 5 · Failover, done by the operator

- In a second terminal, watch the instances:

```bash
kubectl get pods -n voting-prod -l cnpg.io/cluster=pg -L cnpg.io/instanceRole -w
```

- Kill the primary:

```bash
PRIMARY=$(kubectl get cluster pg -n voting-prod -o jsonpath='{.status.currentPrimary}')
echo "killing $PRIMARY"
kubectl delete pod $PRIMARY -n voting-prod
```

- Within seconds the operator **promotes a replica** to primary, moves `pg-rw` to it, and brings the old Pod back as a replica:

```bash
kubectl get cluster pg -n voting-prod -o jsonpath='{.status.currentPrimary}'; echo
kubectl get endpointslices -n voting-prod -l kubernetes.io/service-name=pg-rw -o jsonpath='{.items[0].endpoints[0].targetRef.name}'; echo
```

- That is level 3 (full lifecycle): what a DBA would do at 3 a.m., done by a controller. Stop the watch (Ctrl+C).

---

## 6 · Move the voting app onto the operator's Postgres

- Turn off the chart's own db (StatefulSet, Service, Secret) with the value from lab 2:

```bash
helm upgrade prod ~/k8s-advanced/2-helm/charts/environments/prod -n voting-prod --reuse-values --set db.enabled=false
kubectl get statefulset,svc -n voting-prod
```

- `db` is gone. worker and result still connect to host `db`. Read [`08-db-service.yaml`](08-db-service.yaml): `db` becomes a DNS alias for `pg-rw`, the current primary:

```bash
kubectl apply -f 08-db-service.yaml
kubectl get svc db -n voting-prod
kubectl exec -n voting-prod deploy/result -- node -e "require('dns').lookup('db',(e,a)=>console.log('db ->',a))"
```

- Restart the clients so they connect to the new database, then vote:

```bash
kubectl rollout restart deploy/worker deploy/result -n voting-prod
kubectl rollout status deploy/worker -n voting-prod
for i in 1 2 3; do curl -s -X POST -d vote=a http://vote.example.com > /dev/null; done
sleep 3
PRIMARY=$(kubectl get cluster pg -n voting-prod -o jsonpath='{.status.currentPrimary}')
kubectl exec -n voting-prod $PRIMARY -c postgres -- psql -U postgres -c "select vote, count(*) from votes group by vote;"
```

- Votes land in the HA cluster, and replicas have them too:

```bash
REPLICA=$(kubectl get pods -n voting-prod -l cnpg.io/cluster=pg,cnpg.io/instanceRole=replica -o jsonpath='{.items[0].metadata.name}')
kubectl exec -n voting-prod $REPLICA -c postgres -- psql -U postgres -c "select count(*) from votes;"
```

- Fail over again while voting: the app keeps working, because `db` → `pg-rw` follows the primary.

```bash
kubectl delete pod $(kubectl get cluster pg -n voting-prod -o jsonpath='{.status.currentPrimary}') -n voting-prod
sleep 20
curl -s -X POST -d vote=b http://vote.example.com > /dev/null
sleep 3
kubectl exec -n voting-prod $(kubectl get cluster pg -n voting-prod -o jsonpath='{.status.currentPrimary}') -c postgres -- psql -U postgres -c "select vote, count(*) from votes group by vote;"
```

- The old votes from the StatefulSet db stay on its PVC (`data-db-0`). For a real move, CloudNativePG can import an existing database at bootstrap (`bootstrap.initdb.import`).
- Lab 4's policies for the old db Pods have nothing left to select; remove them:

```bash
kubectl delete networkpolicy db-from-worker-result db-egress-dns-only -n voting-prod
```

---

## 7 · cert-manager: certificates as objects

- Lab 4 made the TLS certificate with openssl, by hand. It expires in 30 days and nobody will remember. cert-manager is an operator for certificates.
- Install it:

```bash
kubectl apply -f https://github.com/cert-manager/cert-manager/releases/download/v1.22.0/cert-manager.yaml
kubectl rollout status deployment/cert-manager-webhook -n cert-manager
kubectl get crd | grep cert-manager.io
```

- New types: `Issuer` / `ClusterIssuer` (who signs), `Certificate` (what you want), `CertificateRequest`, and for ACME (Let's Encrypt) `Order` and `Challenge`.
- Read [`09-cert-manager-ca.yaml`](09-cert-manager-ca.yaml): a small private CA for the lab, and an Issuer that signs with it. (With a public domain you would use a Let's Encrypt `ClusterIssuer` instead.)

```bash
kubectl apply -f 09-cert-manager-ca.yaml
kubectl get clusterissuers
kubectl get certificate -n cert-manager
```

- Read [`10-vote-certificate.yaml`](10-vote-certificate.yaml): desired state = "a valid certificate for vote and result in Secret `vote-tls`". Remove lab 4's hand-made Secret and let the operator own it:

```bash
kubectl delete secret vote-tls -n voting-prod
kubectl apply -f 10-vote-certificate.yaml
kubectl get certificate,certificaterequest -n voting-prod
kubectl get secret vote-tls -n voting-prod -o jsonpath='{.data.tls\.crt}' | base64 -d | openssl x509 -noout -subject -issuer -enddate
```

- Issued by `Voting Lab CA`, valid 1 hour. HAProxy picks up the new Secret by itself. Test with the CA from the Secret:

```bash
kubectl get secret vote-tls -n voting-prod -o jsonpath='{.data.ca\.crt}' | base64 -d > lab-ca.crt
NODE_IP=$(kubectl get node voting-control-plane -o jsonpath='{.status.addresses[0].address}')
curl -s --cacert lab-ca.crt --resolve vote.example.com:30443:$NODE_IP https://vote.example.com:30443 | grep -o "<title>.*</title>"
```

- Watch it **renew** by itself (every ~2 minutes with these lab settings):

```bash
kubectl get certificate vote-tls -n voting-prod -o jsonpath='{.status.notAfter}{"  revision "}{.status.revision}{"\n"}'
sleep 150
kubectl get certificate vote-tls -n voting-prod -o jsonpath='{.status.notAfter}{"  revision "}{.status.revision}{"\n"}'
```

- New expiry, higher revision: renewed with nobody involved. In production: `duration: 2160h` (90 days), renewed 30 days before.
- Stop the fast renewals: make the certificate last 30 days:

```bash
kubectl patch certificate vote-tls -n voting-prod --type merge -p '{"spec":{"duration":"720h","renewBefore":"240h"}}'
rm -f lab-ca.crt
```

---

## Checkpoint

- What are the four steps of a reconcile loop? Which controller recreated the deleted vote Pod?
- What did the Poll CRD give us by itself, and what did it not do?
- spec vs status: who writes each?
- The controller reverted a hand edit of `vote-config`. Why does "level-triggered" matter?
- Why is "every field needs one owner" a problem when both Helm and the controller manage `vote-config`?
- What happened to `pg-rw` when the primary was deleted, and who did it?
- Why did the app keep working after the failover?
- What does cert-manager do that the openssl commands of lab 4 did not?
- Name an operator for something your team runs today.
