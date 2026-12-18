# Lab 4 · Kubernetes security

Secure the running voting app (release `prod`, namespace `voting-prod`), one layer at a time.

## Concepts

**Every API request passes three gates, in order**

```
kubectl / Pod / CI ──► 1 Authentication ──► 2 Authorization ──► 3 Admission ──► etcd
                        who are you?         may you do this?    is this object acceptable?
                        fail: 401            fail: 403           fail: rejected with a reason
```

- **Authentication**: certificates, tokens, OIDC. Kubernetes has **no user objects**: a user is whoever presents a certificate signed by the cluster CA (or a token from a trusted provider).
- **Authorization**: **RBAC**. Allow-only: anything not allowed is refused. No deny rules.
- **Admission**: checks or changes objects before they are stored. Example: **Pod Security Admission**.

**Identities**
- **Users** (humans): client certificates in kubeconfig, or OIDC from an identity provider (Keycloak, Entra ID, Okta) in real clusters
- **ServiceAccounts** (Pods, pipelines): Kubernetes objects; their tokens are short-lived and mounted into Pods

**RBAC: four objects**

| Object | Says | Scope |
|---|---|---|
| Role | WHAT: verbs on resources | one namespace |
| ClusterRole | WHAT | cluster-wide, or reusable in many namespaces |
| RoleBinding | WHO gets a Role or ClusterRole | one namespace |
| ClusterRoleBinding | WHO gets a ClusterRole | everywhere |

- Built-in ClusterRoles: `view` (read, **not Secrets**), `edit` (change apps, read Secrets), `admin` (+ RBAC in the namespace), `cluster-admin` (everything)
- **Least privilege**: give the smallest role, in one namespace, to a group rather than a person

**Inside the cluster**
- **Secrets**: base64 is encoding, not encryption. Protection = RBAC + encryption at rest + an external store (Vault, cloud secret managers).
- **securityContext**: what a container may do on its node (non-root, read-only filesystem, no capabilities, seccomp)
- **Pod Security Admission**: a namespace label decides which Pods are accepted: `privileged`, `baseline`, `restricted`
- **NetworkPolicy**: which Pods may talk to which. Default: everyone talks to everyone.
- **TLS**: encrypt traffic from outside (here at the Ingress); Pod-to-Pod encryption comes with a service mesh (lab 6).
- Beyond this lab: image scanning (Trivy), signed images (cosign), policy engines (Kyverno, OPA Gatekeeper), audit logs.

## Files

| File | What |
|---|---|
| [`01-ci-deployer.yaml`](01-ci-deployer.yaml) | ServiceAccount `ci-deployer` + RoleBinding to `edit` in voting-prod |
| [`02-pod-reader-role.yaml`](02-pod-reader-role.yaml) | our own Role: read Pods and logs |
| [`03-dev1-csr.yaml`](03-dev1-csr.yaml) | CertificateSigningRequest for user dev1 (group voting-devs) |
| [`04-devs-pod-reader.yaml`](04-devs-pod-reader.yaml) | RoleBinding: group voting-devs → pod-reader |
| [`05-root-pod.yaml`](05-root-pod.yaml) | a Pod with no security settings |
| [`06-netpol-default-deny.yaml`](06-netpol-default-deny.yaml) | deny all incoming traffic in voting-prod |
| [`07-netpol-allow-app.yaml`](07-netpol-allow-app.yaml) | allow only the app's real paths |
| [`08-netpol-db-egress.yaml`](08-netpol-db-egress.yaml) | db may only do DNS lookups outbound |

---

## 1 · Authentication: who am I?

```bash
cd ~/k8s-advanced/4-security
kubectl config use-context kind-voting
kubectl auth whoami
```

- Your kubeconfig holds a client certificate made by KinD. Read it:

```bash
kubectl config view --raw -o jsonpath='{.users[?(@.name=="kind-cilium")].user.client-certificate-data}' | base64 -d | openssl x509 -noout -subject -issuer -enddate
```

- `CN` = user name, `O` = group. Your group (`kubeadm:cluster-admins`) is bound to `cluster-admin`: you may do everything.
- No credentials at all: the API server answers, but as `system:anonymous`:

```bash
APISERVER=$(kubectl config view --minify -o jsonpath='{.clusters[0].cluster.server}')
curl -sk $APISERVER/api/v1/namespaces/voting-prod/pods | grep -E '"(code|message)"'
```

- `403`: anonymous is authenticated as nobody, then refused by authorization.

---

## 2 · ServiceAccounts: identities for Pods and pipelines

- The voting app's Pods never call the API, so the chart turned the token off (`automountServiceAccountToken: false` in `common`):

```bash
kubectl get pods -n voting-prod -l app=vote -o jsonpath='{.items[0].spec.automountServiceAccountToken}'; echo
kubectl exec -n voting-prod deploy/vote -- ls /var/run/secrets/kubernetes.io/serviceaccount
```

- `No such file`: a compromised vote Pod has no Kubernetes credentials to steal. Do this for every app that does not need the API.
- A pipeline does need the API. Read [`01-ci-deployer.yaml`](01-ci-deployer.yaml): a ServiceAccount with `edit` in voting-prod only.

```bash
kubectl apply -f 01-ci-deployer.yaml
kubectl get serviceaccount,rolebinding -n voting-prod
```

- Test permissions without logging in, by **impersonating** (`--as`):

```bash
CI=system:serviceaccount:voting-prod:ci-deployer
kubectl auth can-i update deployments -n voting-prod --as $CI
kubectl auth can-i delete pods -n voting-prod --as $CI
kubectl auth can-i get pods -n kube-system --as $CI
kubectl auth can-i get nodes --as $CI
kubectl auth can-i create rolebindings -n voting-prod --as $CI
```

- Apps in its namespace: yes. Other namespaces, nodes, RBAC: no.
- A real pipeline gets a short-lived token. Make one, and use it as a kubeconfig user:

```bash
TOKEN=$(kubectl create token ci-deployer -n voting-prod --duration=1h)
kubectl config set-credentials ci-deployer --token=$TOKEN
kubectl config set-context ci --cluster=kind-voting --user=ci-deployer --namespace=voting-prod
kubectl --context ci auth whoami
kubectl --context ci get deploy
kubectl --context ci get pods -n kube-system
```

- The token is a signed JWT with an expiry. Decode its middle part (no secret needed to read it, only to forge it):

```bash
echo $TOKEN | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null; echo
```

---

## 3 · A human user: dev1

- No user objects exist; a user is a certificate signed by the cluster CA:
  - `CN=dev1` → user name
  - `O=voting-devs` → group
- Make a key and a signing request:

```bash
openssl genrsa -out dev1.key 2048
openssl req -new -key dev1.key -subj "/CN=dev1/O=voting-devs" -out dev1.csr
```

- Read [`03-dev1-csr.yaml`](03-dev1-csr.yaml). Send the request; it waits for an admin:

```bash
sed "s|REQUEST|$(base64 < dev1.csr | tr -d '\n')|" 03-dev1-csr.yaml | kubectl apply -f -
kubectl get csr dev1
kubectl certificate approve dev1
kubectl get csr dev1 -o jsonpath='{.status.certificate}' | base64 -d > dev1.crt
openssl x509 -in dev1.crt -noout -subject -issuer
```

- A kubeconfig user and context for dev1:

```bash
kubectl config set-credentials dev1 --client-key=dev1.key --client-certificate=dev1.crt --embed-certs=true
kubectl config set-context dev1 --cluster=kind-voting --user=dev1 --namespace=voting-prod
kubectl --context dev1 auth whoami
kubectl --context dev1 get pods
```

- Authenticated (the API server knows dev1), but `Forbidden`: nothing is allowed yet.
- Read [`02-pod-reader-role.yaml`](02-pod-reader-role.yaml) (our own Role: Pods and logs, read only) and [`04-devs-pod-reader.yaml`](04-devs-pod-reader.yaml) (given to the **group**):

```bash
kubectl apply -f 02-pod-reader-role.yaml -f 04-devs-pod-reader.yaml
kubectl --context dev1 get pods
kubectl --context dev1 logs db-0 --tail=3
kubectl --context dev1 get svc
kubectl --context dev1 delete pod db-0
kubectl --context dev1 get pods -n voting-uat
```

- Pods and logs: yes. Services, delete, other namespaces: no. Exactly what the Role lists.
- The next developer only needs a certificate with `O=voting-devs`: no RBAC change.
- Who may do what? Ask the API:

```bash
kubectl auth can-i --list --as dev1 --as-group voting-devs -n voting-prod | head -8
kubectl get rolebindings -n voting-prod -o wide
```

---

## 4 · Secrets: protected by RBAC, not by encryption

- The db password, as stored:

```bash
kubectl get secret db-credentials -n voting-prod -o yaml | grep -A3 "^data:"
kubectl get secret db-credentials -n voting-prod -o jsonpath='{.data.POSTGRES_PASSWORD}' | base64 -d; echo
```

- base64 is an **encoding**: anyone who can read the Secret has the password.
- Who can read it?

```bash
kubectl auth can-i get secrets -n voting-prod --as dev1 --as-group voting-devs
kubectl auth can-i get secrets -n voting-prod --as system:serviceaccount:voting-prod:ci-deployer
```

- dev1: no. ci-deployer: **yes**, because `edit` includes Secrets. And whoever can create Pods can mount any Secret of the namespace into one.
- In etcd, the cluster database, the value is plain bytes unless **encryption at rest** is configured:

```bash
kubectl exec -n kube-system etcd-voting-control-plane -- etcdctl --endpoints=https://127.0.0.1:2379 --cacert=/etc/kubernetes/pki/etcd/ca.crt --cert=/etc/kubernetes/pki/etcd/server.crt --key=/etc/kubernetes/pki/etcd/server.key get /registry/secrets/voting-prod/db-credentials | strings | grep -A1 POSTGRES_PASSWORD
```

- So, for Secrets:
  - very few identities get `get`/`list` on Secrets
  - turn on encryption at rest (`EncryptionConfiguration` on the API server), or use a KMS
  - keep real secrets out of Git: Sealed Secrets, External Secrets Operator, Vault
  - the stock worker and result images have `postgres/postgres` built in; a real app reads the password from the Secret

---

## 5 · securityContext and Pod Security Admission

- The `common` chart from lab 2 hardens every Pod. See it in the running app:

```bash
kubectl get pod -n voting-prod -l app=vote -o jsonpath='{.items[0].spec.securityContext}'; echo
kubectl get pod -n voting-prod -l app=vote -o jsonpath='{.items[0].spec.containers[0].securityContext}'; echo
kubectl exec -n voting-prod deploy/vote -- id
kubectl exec -n voting-prod deploy/vote -- touch /hacked
kubectl exec -n voting-prod deploy/vote -- touch /tmp/ok
```

- Not root (uid 10001), and `Read-only file system`: an attacker inside vote cannot change its code or install tools. Only `/tmp` (an emptyDir) is writable.

| Setting | Stops |
|---|---|
| `runAsNonRoot`, `runAsUser` | running as root |
| `readOnlyRootFilesystem` | changing files in the container |
| `capabilities: drop ALL` | root's special powers (raw sockets, changing ownership ...) |
| `allowPrivilegeEscalation: false` | becoming root later (setuid binaries) |
| `seccompProfile: RuntimeDefault` | unusual system calls |

- The namespace **enforces** this, through its Pod Security label:

```bash
kubectl get namespace voting-prod --show-labels
```

- Read [`05-root-pod.yaml`](05-root-pod.yaml): no security settings at all. Into `default` (no label) it is accepted; into `voting-prod` it is refused **before it exists**:

```bash
kubectl apply -f 05-root-pod.yaml -n default
kubectl apply -f 05-root-pod.yaml -n voting-prod
```

- The error lists every rule broken. That is the admission gate.

```bash
kubectl exec root-shell -n default -- id
kubectl delete -f 05-root-pod.yaml -n default
```

- Which namespaces would break under `restricted`? A server-side dry run changes nothing:

```bash
kubectl label --dry-run=server --overwrite namespace kube-system pod-security.kubernetes.io/enforce=restricted
kubectl label --dry-run=server --overwrite namespace haproxy-controller pod-security.kubernetes.io/enforce=restricted
```

- Safe rollout: `warn: restricted` and `audit: restricted` first, `enforce` once the warnings are gone. Existing Pods are never removed by a label.

---

## 6 · NetworkPolicies: only the paths the app needs

- A client Pod outside the app, in `default`:

```bash
kubectl run client --image=nicolaka/netshoot:v0.13 -n default -- sleep infinity
kubectl wait --for=condition=Ready pod/client -n default --timeout=120s
```

- Today anything reaches anything, even the database and the queue:

```bash
kubectl exec -n default client -- curl -s -o /dev/null -w "vote:  %{http_code}\n" -m 3 http://vote.voting-prod
kubectl exec -n default client -- nc -zv -w 3 redis.voting-prod 6379
kubectl exec -n default client -- nc -zv -w 3 db.voting-prod 5432
```

- Read [`06-netpol-default-deny.yaml`](06-netpol-default-deny.yaml): selects every Pod, allows nothing in.

```bash
kubectl apply -f 06-netpol-default-deny.yaml
sleep 3
curl -s -o /dev/null -w "vote via Ingress: %{http_code}\n" -m 5 http://vote.example.com
kubectl exec -n default client -- nc -zv -w 3 db.voting-prod 5432
```

- Everything is cut, the app too: HAProxy cannot reach vote, worker cannot reach Redis.
- Read [`07-netpol-allow-app.yaml`](07-netpol-allow-app.yaml): one policy per arrow of the app.

```bash
kubectl apply -f 07-netpol-allow-app.yaml
kubectl get networkpolicy -n voting-prod
sleep 3
curl -s -o /dev/null -w "vote via Ingress: %{http_code}\n" http://vote.example.com
curl -s -X POST -d vote=b http://vote.example.com > /dev/null
kubectl exec -n voting-prod db-0 -- psql -U postgres -c "select vote, count(*) from votes group by vote;"
```

- The app works again, end to end. The outsider is still blocked:

```bash
kubectl exec -n default client -- curl -s -o /dev/null -w "vote:  %{http_code}\n" -m 3 http://vote.voting-prod || echo "client -> vote: blocked"
kubectl exec -n default client -- nc -zv -w 3 redis.voting-prod 6379 || echo "client -> redis: blocked"
kubectl exec -n default client -- nc -zv -w 3 db.voting-prod 5432 || echo "client -> db: blocked"
```

- Even inside the app, vote may not reach the database (only worker and result may). vote's image has Python:

```bash
kubectl exec -n voting-prod deploy/vote -- python -c "import socket; socket.create_connection(('db',5432),3); print('connected')" || echo "vote -> db: blocked"
```

- **Egress**: the database should never start connections. Before:

```bash
kubectl exec -n voting-prod db-0 -- wget -q -O /dev/null -T 3 http://example.com && echo "db -> internet: allowed"
```

- Read [`08-netpol-db-egress.yaml`](08-netpol-db-egress.yaml): only DNS out.

```bash
kubectl apply -f 08-netpol-db-egress.yaml
sleep 3
kubectl exec -n voting-prod db-0 -- wget -q -O /dev/null -T 3 http://example.com || echo "db -> internet: blocked"
curl -s -X POST -d vote=a http://vote.example.com > /dev/null
kubectl exec -n voting-prod db-0 -- psql -U postgres -c "select count(*) from votes;"
```

- Votes still arrive: replies to accepted connections are always allowed (policies are **stateful**).
- Rules to remember:
  - a Pod selected by no policy accepts everything
  - once selected, only what some policy allows gets through; policies only **add**
  - selection is by **labels**, not IPs
  - traffic from the Pod's own node (kubelet probes) is always allowed
  - the CNI enforces policies (lab 3); kindnet does, Flannel does not

---

## 7 · TLS at the Ingress

- A certificate for both host names. Self-signed here; real setups use a CA, usually through cert-manager (lab 5):

```bash
openssl req -x509 -newkey rsa:2048 -nodes -days 30 -keyout tls.key -out tls.crt \
  -subj "/CN=vote.example.com" -addext "subjectAltName=DNS:vote.example.com,DNS:result.example.com"
kubectl create secret tls vote-tls -n voting-prod --cert=tls.crt --key=tls.key
kubectl get secret vote-tls -n voting-prod
```

- The environment chart has an optional `ingress.tlsSecret` value: it adds a `tls:` section to the Ingress.

```bash
grep -n -A4 "with .Values.ingress.tlsSecret" ~/k8s-advanced/2-helm/charts/environments/prod/templates/ingress.yaml
helm upgrade prod ~/k8s-advanced/2-helm/charts/environments/prod -n voting-prod --reuse-values --set ingress.tlsSecret=vote-tls
kubectl get ingress -n voting-prod
```

- HAProxy listens for HTTPS on its Service port 443. Fix that NodePort to 30443 and call a node directly (from the Linux VM, which reaches the KinD network):

```bash
kubectl -n haproxy-controller patch svc haproxy-kubernetes-ingress -p '{"spec":{"ports":[{"port":443,"nodePort":30443}]}}'
NODE_IP=$(kubectl get node voting-control-plane -o jsonpath='{.status.addresses[0].address}')
curl -s --cacert tls.crt --resolve vote.example.com:30443:$NODE_IP https://vote.example.com:30443 | grep -o "<title>.*</title>"
curl -s --resolve vote.example.com:30443:$NODE_IP https://vote.example.com:30443 > /dev/null || echo "without our CA: certificate not trusted"
```

- The certificate HAProxy presents:

```bash
openssl s_client -connect $NODE_IP:30443 -servername vote.example.com < /dev/null 2>/dev/null | openssl x509 -noout -subject -ext subjectAltName
```

- TLS ends at HAProxy; from HAProxy to the Pods traffic is plain HTTP inside the cluster. Lab 6 (service mesh) encrypts that part too.

---

## Clean up

- Keep the NetworkPolicies and TLS: the app is now secured. Remove the test identities and the client:

```bash
kubectl delete pod client -n default
kubectl config use-context kind-voting
kubectl config delete-context dev1
kubectl config delete-user dev1
kubectl config delete-context ci
kubectl config delete-user ci-deployer
kubectl delete csr dev1
rm -f dev1.key dev1.csr dev1.crt
```

---

## Checkpoint

- `401` vs `403`: which gate failed in each case?
- Why does the vote Pod have no ServiceAccount token, and why is that good?
- dev1 has no user object anywhere. How does the API server know who dev1 is, and which group?
- Role vs ClusterRole, RoleBinding vs ClusterRoleBinding: which ones gave dev1 its rights?
- Who could read the db password, and why is base64 not protection?
- Where was the root Pod stopped: authentication, authorization or admission?
- After the default-deny policy, why did the whole app stop? Which policy let worker reach Redis?
- Why could db still answer worker after the egress policy blocked db's outgoing traffic?
- Where does TLS end in this setup, and what is still unencrypted?
