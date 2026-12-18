# Lab 6 · Securing the payments setup

Goal: close the doors that labs 1–5 left open. Covers:
- identities: ServiceAccounts for Pods, certificates for people
- RBAC: Roles, ClusterRoles and bindings, and `kubectl auth can-i`
- Secrets: who may read them, and how they are stored
- securityContext: not root, read-only filesystem, no extra capabilities
- Pod Security Admission: the namespace decides which Pods are accepted
- NetworkPolicies: default deny, then allow only the arrows of the payments story
- TLS on the Ingress: port 8443 finally speaks HTTPS

Builds on: [Lab 5](../5-networking-with-pod/lab.md) (payments, notify, payments-db, netshoot, whoami, Traefik and the Ingresses). Next: lab 7 · Helm (later).

Time: about 2 hours.

---

## Before you start

```bash
cd learner/k8s/labs/6-secure-pod
kubectl get deploy,sts,pods -n payments
kubectl get ingress -n payments
```

- payments, notify and payments-db are running; netshoot and whoami are still there from lab 5.
- Check that a payment still goes through the Ingress (plain HTTP for now).

```bash
curl -s -H 'Host: payments.lab.local' localhost:8443/; echo
```

---

## 1 · Who is asking? ServiceAccounts

- Every request to the API server has an identity. Yours comes from the client certificate in your kubeconfig, made by KinD.

```bash
kubectl auth whoami
```

- `system:masters` (or `kubeadm:cluster-admins`) is a group with every permission. Fine for the cluster owner, not for apps or teammates.
- Pods get an identity too: a **ServiceAccount**. Every namespace has one called `default`.

```bash
kubectl get serviceaccounts
```

- Read [`01-sa-reporter.yaml`](01-sa-reporter.yaml): a ServiceAccount `reporter`, and a Pod that runs as it.

```bash
kubectl apply -f 01-sa-reporter.yaml
kubectl wait --for=condition=Ready pod/reporter --timeout=120s
```

- The kubelet puts a short-lived token, the cluster CA and the namespace into the Pod (a projected volume, lab 4).

```bash
kubectl exec reporter -- ls /var/run/secrets/kubernetes.io/serviceaccount
```

- Use the token to ask the API server for the Pods in `payments`. The API server is reachable at `kubernetes.default.svc`.

```bash
kubectl exec reporter -- sh -c 'curl -s --cacert /var/run/secrets/kubernetes.io/serviceaccount/ca.crt -H "Authorization: Bearer $(cat /var/run/secrets/kubernetes.io/serviceaccount/token)" https://kubernetes.default.svc/api/v1/namespaces/payments/pods | jq -r .message'
```

- `403 Forbidden`: the API server knows **who** it is (authentication worked), but nothing allows it (authorization said no).
- A new identity can do nothing until someone grants it something.

---

## 2 · RBAC: a Role and a RoleBinding

- Read [`02-role-pod-reader.yaml`](02-role-pod-reader.yaml):
  - the Role says **what**: get, list, watch on pods and pods/log
  - the RoleBinding says **who**: the ServiceAccount `reporter`
  - both live in namespace `payments` and only work there

```bash
kubectl apply -f 02-role-pod-reader.yaml
kubectl get role,rolebinding
```

- Ask the API server what `reporter` may do, without logging in as it (`--as` impersonates).

```bash
SA=system:serviceaccount:payments:reporter
kubectl auth can-i list pods --as $SA
kubectl auth can-i delete pods --as $SA
kubectl auth can-i list secrets --as $SA
kubectl auth can-i list pods --as $SA -n kube-system
```

- Only what the Role names, only in its namespace. Everything else is denied: RBAC has no "deny" rules, just nothing allowed by default.
- The same call from the Pod now works.

```bash
kubectl exec reporter -- sh -c 'curl -s --cacert /var/run/secrets/kubernetes.io/serviceaccount/ca.crt -H "Authorization: Bearer $(cat /var/run/secrets/kubernetes.io/serviceaccount/token)" https://kubernetes.default.svc/api/v1/namespaces/payments/pods | jq -r ".items[].metadata.name"'
```

- The full list for an identity:

```bash
kubectl auth can-i --list --as $SA | head -8
```

- Kubernetes ships ClusterRoles for common jobs. `view`, `edit` and `admin` are meant to be bound per namespace.

```bash
kubectl get clusterrole view edit admin cluster-admin
```

---

## 3 · A person: dev1 with a client certificate

- Kubernetes has no user database. A user is whoever presents a certificate signed by the cluster CA (or a token from an identity provider in real clusters).
- In the certificate:
  - the CN is the user name
  - the O fields are the groups
- Make a key and a certificate signing request for `dev1` in group `payments-devs`.

```bash
openssl genrsa -out dev1.key 2048
openssl req -new -key dev1.key -subj "/CN=dev1/O=payments-devs" -out dev1.csr
```

- Read [`03-csr-dev1.yaml`](03-csr-dev1.yaml), then send the request to the cluster.

```bash
sed "s|REQUEST|$(base64 < dev1.csr | tr -d '\n')|" 03-csr-dev1.yaml | kubectl apply -f -
kubectl get csr dev1
```

- `Pending`: an admin must approve it. You are the admin.

```bash
kubectl certificate approve dev1
kubectl get csr dev1
kubectl get csr dev1 -o jsonpath='{.status.certificate}' | base64 -d > dev1.crt
openssl x509 -in dev1.crt -noout -subject -enddate
```

- Add dev1 to your kubeconfig as a second user and context.

```bash
kubectl config set-credentials dev1 --client-key=dev1.key --client-certificate=dev1.crt --embed-certs=true
kubectl config set-context dev1@payments --cluster=kind-payments --user=dev1 --namespace=payments
kubectl config get-contexts
```

- As dev1: known, but allowed nothing.

```bash
kubectl --context dev1@payments auth whoami
kubectl --context dev1@payments get pods
```

- Read [`04-rolebinding-devs-view.yaml`](04-rolebinding-devs-view.yaml): the built-in ClusterRole `view`, bound to the **group** in namespace payments only.

```bash
kubectl apply -f 04-rolebinding-devs-view.yaml
kubectl --context dev1@payments get pods
kubectl --context dev1@payments get pods -n kube-system
kubectl --context dev1@payments delete pod reporter
```

- Read in payments: yes. Other namespaces, deleting: no.
- Binding to the group means a new teammate only needs a certificate with `O=payments-devs`, no new binding.

---

## 4 · Secrets: protected by RBAC, not by encryption

- `view` deliberately leaves out Secrets.

```bash
kubectl --context dev1@payments get secrets
kubectl auth can-i get secrets --as $SA
```

- Anyone who **may** read a Secret can read its value: base64 is an encoding, not encryption.

```bash
kubectl get secret payments-db -o jsonpath='{.data.POSTGRES_PASSWORD}'; echo
kubectl get secret payments-db -o jsonpath='{.data.POSTGRES_PASSWORD}' | base64 -d; echo
```

- And in etcd, the cluster's database, the value is stored as plain bytes unless encryption at rest is configured. etcd runs as a static Pod on the control plane; its image includes `etcdctl`.

```bash
kubectl exec -n kube-system etcd-payments-control-plane -- etcdctl --endpoints=https://127.0.0.1:2379 --cacert=/etc/kubernetes/pki/etcd/ca.crt --cert=/etc/kubernetes/pki/etcd/server.crt --key=/etc/kubernetes/pki/etcd/server.key get /registry/secrets/payments/payments-db | grep -a -o 'lab-only-password'
```

- So:
  - keep `get`/`list` on Secrets for the few who need them
  - enable encryption at rest in real clusters (or use an external secret store)
  - remember that `create pods` in a namespace means reading its Secrets anyway, by mounting them

---

## 5 · securityContext: what a container may do

- Read [`05-pod-root.yaml`](05-pod-root.yaml): no securityContext at all.

```bash
kubectl apply -f 05-pod-root.yaml -n payments
kubectl wait --for=condition=Ready pod/as-root --timeout=60s
kubectl exec as-root -- id
kubectl exec as-root -- sh -c 'echo hacked > /etc/motd && cat /etc/motd'
```

- Root inside the container, and it can change the container's own files. Combined with a runtime bug or a hostPath mount, root inside is one step from root on the node.
- Read [`06-pod-hardened.yaml`](06-pod-hardened.yaml):
  - Pod level: not root, user 10001, the default seccomp profile
  - container level: no privilege escalation, read-only root filesystem, every Linux capability dropped
  - a small emptyDir for /tmp

```bash
kubectl apply -f 06-pod-hardened.yaml -n payments
kubectl wait --for=condition=Ready pod/hardened --timeout=60s
kubectl exec hardened -- id
kubectl exec hardened -- sh -c 'echo hacked > /etc/motd'
kubectl exec hardened -- sh -c 'echo fine > /tmp/x && cat /tmp/x'
```

- `runAsNonRoot` alone is a check, not a change. Read [`07-pod-nonroot-fails.yaml`](07-pod-nonroot-fails.yaml): busybox runs as root, so the kubelet refuses to start it.

```bash
kubectl apply -f 07-pod-nonroot-fails.yaml -n payments
sleep 5
kubectl get pod nonroot-fails
kubectl describe pod nonroot-fails | grep -m1 'Error:'
kubectl delete pod nonroot-fails
```

---

## 6 · Pod Security Admission: rules per namespace

- Instead of trusting every YAML author, label the namespace with a standard. The API server checks every new Pod.
- Read [`08-ns-restricted.yaml`](08-ns-restricted.yaml): namespace `psa-demo`, enforce `restricted`.

```bash
kubectl apply -f 08-ns-restricted.yaml
kubectl get ns psa-demo --show-labels
```

- The root Pod is rejected before it exists, with the list of what is wrong.

```bash
kubectl apply -f 05-pod-root.yaml -n psa-demo
```

- The hardened Pod is accepted.

```bash
kubectl apply -f 06-pod-hardened.yaml -n psa-demo
kubectl get pods -n psa-demo
```

- What would happen if `payments` enforced `restricted` today? A server-side dry run answers without changing anything.

```bash
kubectl label --dry-run=server --overwrite ns payments pod-security.kubernetes.io/enforce=restricted
```

- The warning names one Pod "and 10 other pods", and the rules they break: allowPrivilegeEscalation, capabilities, runAsNonRoot, seccompProfile. Almost every Pod in the namespace.
- Existing Pods are never removed by a label; only new Pods are checked. A safe rollout:
  - `enforce: baseline` now, which blocks the dangerous things (privileged, host namespaces, hostPath)
  - `warn: restricted`, to see what still needs work

```bash
kubectl label --overwrite ns payments pod-security.kubernetes.io/enforce=baseline pod-security.kubernetes.io/warn=restricted
```

---

## 7 · Harden notify and payments

- [`09-harden-notify.yaml`](09-harden-notify.yaml) and [`10-harden-payments.yaml`](10-harden-payments.yaml) are **patches**: only the securityContext parts, merged into the existing Deployments.
- payments' image runs as user `app`, a name. `runAsNonRoot` needs a number to check, so the patch sets `runAsUser`.

```bash
kubectl patch deploy notify --patch-file 09-harden-notify.yaml
kubectl patch deploy payments --patch-file 10-harden-payments.yaml
kubectl rollout status deploy/notify
kubectl rollout status deploy/payments --timeout=180s
```

- No warnings this time for the new Pods. Check the user inside each:

```bash
kubectl exec deploy/notify -- id
kubectl exec deploy/payments -c payments -- id
curl -s -H 'Host: payments.lab.local' localhost:8443/; echo
```

- Run the dry run again: the five notify and payments Pods no longer count. What is left are the demo Pods (as-root, reporter, netshoot), the two whoami Pods and payments-db-0. Postgres starts as root and then switches user, so payments-db needs more work: it stays under `baseline`.

```bash
kubectl label --dry-run=server --overwrite ns payments pod-security.kubernetes.io/enforce=restricted
```

---

## 8 · NetworkPolicies: default deny

- Lab 5 showed that every Pod reaches every Pod. netshoot, a debugging Pod, can talk to the database port:

```bash
kubectl exec netshoot -- nc -zv -w 2 payments-db-0.payments-db 5432
kubectl exec netshoot -- curl -s -m 2 notify:8080/ | head -c 80; echo
```

- KinD's network plug-in (kindnet) enforces NetworkPolicies. Read [`11-netpol-default-deny.yaml`](11-netpol-default-deny.yaml): it selects every Pod in payments and allows no incoming traffic.

```bash
kubectl apply -f 11-netpol-default-deny.yaml
kubectl get networkpolicy
```

- netshoot is cut off now:

```bash
kubectl exec netshoot -- nc -zv -w 2 payments-db-0.payments-db 5432
kubectl exec netshoot -- curl -s -m 2 notify:8080/ || echo "notify: no answer"
```

- And so is the real traffic: Traefik → payments, payments → notify and payments → payments-db. The payments Pods turn not ready (their readiness check cannot reach the database), and the request fails: no answer within 5 seconds (`000`), or `404` once Traefik drops the route because payments has no ready Pod.

```bash
curl -s -m 5 -o /dev/null -w "%{http_code}\n" -H 'Host: payments.lab.local' localhost:8443/
kubectl get pods -l app=payments
```

- The kubelet's probes still reach the Pods: that is how it can tell they are not ready.

- A NetworkPolicy only adds allowed traffic. Read [`12-netpol-allow.yaml`](12-netpol-allow.yaml): three policies, one per arrow of the payments story, each naming the source Pods and the port.

```bash
kubectl apply -f 12-netpol-allow.yaml
kubectl get networkpolicy
sleep 5
curl -s -X POST -H 'Host: payments.lab.local' localhost:8443/payments -H 'Content-Type: application/json' -d '{"to":"ACC-3003","amount":300}'; echo
kubectl logs -l app=notify --tail 5 --prefix | grep ACC-3003
```

- The payment flows again. netshoot is still blocked: it is not in any allow rule.

```bash
kubectl exec netshoot -- nc -zv -w 2 payments-db-0.payments-db 5432
kubectl exec netshoot -- curl -s -m 2 notify:8080/ || echo "notify: no answer"
```

- whoami lost its traffic too (no rule lets Traefik reach it). Allow it the same way if you still want it; step 9 does not need it.
- Policies are about Pods and labels, not IPs: a new payments Pod gets the same access as soon as it starts.

---

## 9 · TLS on the Ingress

- Port 8443 has carried plain HTTP since lab 5. Make a self-signed certificate for the lab host names (a real setup gets one from a CA, often with cert-manager).

```bash
openssl req -x509 -newkey rsa:2048 -nodes -days 30 -keyout tls.key -out tls.crt -subj "/CN=payments.lab.local" -addext "subjectAltName=DNS:payments.lab.local,DNS:whoami.lab.local"
openssl x509 -in tls.crt -noout -subject
openssl x509 -in tls.crt -noout -text | grep -A1 'Subject Alternative Name'
```

- Store it as a Secret of type `kubernetes.io/tls`, next to the Ingress.

```bash
kubectl create secret tls lab-tls --cert=tls.crt --key=tls.key
kubectl get secret lab-tls
```

- Read [`13-traefik-tls.yaml`](13-traefik-tls.yaml): Traefik gets an HTTPS entry point `websecure` on :8443, and NodePort 30080 now leads to it.

```bash
kubectl apply -f 13-traefik-tls.yaml
kubectl rollout status deploy/traefik -n ingress
```

- Read [`14-ingress-tls.yaml`](14-ingress-tls.yaml): lab 5's host rules plus a `tls` section naming the Secret.

```bash
kubectl apply -f 14-ingress-tls.yaml
```

- HTTPS now. `--resolve` maps the name to 127.0.0.1 without /etc/hosts; `--cacert` trusts our own certificate.

```bash
curl -s --cacert tls.crt --resolve payments.lab.local:8443:127.0.0.1 https://payments.lab.local:8443/; echo
curl -s --cacert tls.crt --resolve payments.lab.local:8443:127.0.0.1 -X POST https://payments.lab.local:8443/payments -H 'Content-Type: application/json' -d '{"to":"ACC-4004","amount":400}'; echo
```

- Plain HTTP on the same port no longer reaches payments (Traefik answers `404 page not found`), and without `--cacert` curl refuses the unknown issuer:

```bash
curl -s -m 3 -H 'Host: payments.lab.local' localhost:8443/; echo
curl -s -m 3 --resolve payments.lab.local:8443:127.0.0.1 https://payments.lab.local:8443/ || echo "curl: certificate not trusted"
```

- See the certificate Traefik presents:

```bash
openssl s_client -connect 127.0.0.1:8443 -servername payments.lab.local </dev/null 2>/dev/null | openssl x509 -noout -subject -issuer
```

- If you added the names to /etc/hosts in lab 5, the browser works too, at `https://payments.lab.local:8443/`, after accepting the self-signed certificate.
- TLS ends at Traefik: from Traefik to payments, traffic is plain HTTP inside the cluster. Encrypting that hop too is what a service mesh (mTLS) does.

---

## Clean up

- Keep the hardened Deployments, the NetworkPolicies, the namespace labels, TLS and dev1: later labs build on a secured setup.
- Remove the demos and the private keys in this folder.

```bash
kubectl delete pod reporter as-root hardened
kubectl delete ns psa-demo
rm -f dev1.csr tls.key
```

- `dev1.key`, `dev1.crt` and `tls.crt` stay for later labs. This folder's `.gitignore` keeps keys and certificates out of git.

---

## Checkpoint

- Authentication or authorization: which one failed for `reporter` in step 1, and how can you tell?
- Role vs ClusterRole, RoleBinding vs ClusterRoleBinding: which pair gives dev1 `view` in payments only?
- Why can dev1 list Pods but not Secrets, and who can read the database password?
- What is the difference between `runAsNonRoot: true` and `runAsUser: 10001`?
- After the default-deny policy, why did payments stop working, and which three policies brought it back?
- Where does TLS end in step 9, and what is still unencrypted?
