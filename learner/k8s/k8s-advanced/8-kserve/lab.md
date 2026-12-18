# Lab 8 · KServe: serving ML models on Kubernetes

Turn a trained machine-learning model into an HTTP service with one object, using everything from the earlier labs: CRDs and operators, Ingress, autoscaling.

## Concepts

**The problem**
- a data scientist hands over a trained model (a file: `model.joblib`, `.onnx`, `.pt`, `.safetensors`...)
- to use it, someone must build a web server around it, a container image, a Deployment, a Service, an Ingress, autoscaling, health checks, a rollout plan... for every model
- KServe does all of that from **one object**

**KServe** (CNCF incubating, started in Kubeflow)
- an **operator** (lab 5): CRD `InferenceService` + a controller
- you give: the model's **format** and **where it is stored** (S3, GCS, Azure, PVC, HTTP, OCI image, Hugging Face)
- it gives: a running model server with a REST/gRPC API, scaling and an external URL

**How it works**

```
  InferenceService "iris"  (format: sklearn, storageUri: gs://...)
         │  KServe controller
         ▼
  ┌──────────────── Pod ─────────────────┐
  │ init: storage-initializer            │  downloads the model into /mnt/models
  │ kserve-container: sklearn server     │  loads it, serves /v1/models/iris:predict
  └──────────────────────────────────────┘
  + Deployment, Service, HPA, Ingress  →  http://iris-ml.example.com
```

- **ServingRuntime / ClusterServingRuntime**: a model server image per format: sklearn, xgboost, lightgbm, PyTorch (TorchServe), TensorFlow, ONNX / Triton, Hugging Face and **vLLM for LLMs**
- KServe chooses the runtime from `modelFormat`
- **predictor** (the model), optional **transformer** (pre/post-processing) and **explainer**

**Two deployment modes**

| | Standard (this lab) | Knative (serverless) |
|---|---|---|
| Creates | Deployment, Service, HPA, Ingress | Knative Service |
| Needs | nothing extra | Knative + Istio or another gateway |
| Scale to zero | no | yes |
| Canary by % | no (use a mesh, lab 6) | yes (`canaryTrafficPercent`) |

**Inference protocols**
- **v1**: `POST /v1/models/<name>:predict` with `{"instances": [...]}`
- **v2 / Open Inference Protocol**: `POST /v2/models/<name>/infer`, typed tensors; the same API in KServe, Triton, Seldon
- LLMs: OpenAI-compatible `/v1/chat/completions` (Hugging Face / vLLM runtime, `LLMInferenceService`)

**The demo model**: **iris**: 4 measurements of a flower (sepal length, sepal width, petal length, petal width) in, one of 3 species out: `0` setosa, `1` versicolor, `2` virginica.

## Files

| File | What |
|---|---|
| [`01-kserve-config.yaml`](01-kserve-config.yaml) | KServe settings: Standard mode, Ingress for HAProxy |
| [`02-iris.yaml`](02-iris.yaml) | the InferenceService: a scikit-learn iris model |
| [`iris-input.json`](iris-input.json) | 3 flowers, v1 protocol |
| [`iris-input-v2.json`](iris-input-v2.json) | 2 flowers, v2 protocol |

---

## 1 · Install KServe

- KServe's webhooks need certificates: cert-manager from lab 5 must be running:

```bash
cd ~/k8s-advanced/8-kserve
kubectl config use-context kind-voting
kubectl get pods -n cert-manager
```

- If lab 5 step 7 was skipped, install it first:

```bash
kubectl apply -f https://github.com/cert-manager/cert-manager/releases/download/v1.22.0/cert-manager.yaml
kubectl rollout status deployment/cert-manager-webhook -n cert-manager
```

- KServe: CRDs and the controller (namespace `kserve`). The manifest is large, so apply it server-side:

```bash
kubectl apply --server-side -f https://github.com/kserve/kserve/releases/download/v0.21.0/kserve.yaml
kubectl rollout status deployment/kserve-controller-manager -n kserve --timeout=300s
```

- The model servers, one per format (cluster-wide). Wait until the webhook answers, so retry if the first try is refused:

```bash
kubectl apply --server-side -f https://github.com/kserve/kserve/releases/download/v0.21.0/kserve-cluster-resources.yaml
kubectl get clusterservingruntimes
```

- `kserve-sklearnserver`, `kserve-xgbserver`, `kserve-tritonserver`, `kserve-huggingfaceserver` (LLMs)... each lists the model formats it supports.
- New types (lab 5):

```bash
kubectl get crd | grep serving.kserve.io
```

- KServe's default is Knative mode, which we do not have. Read [`01-kserve-config.yaml`](01-kserve-config.yaml): Standard mode, and Ingresses for HAProxy:

```bash
kubectl patch configmap inferenceservice-config -n kserve --patch-file 01-kserve-config.yaml
kubectl rollout restart deployment/kserve-controller-manager -n kserve
kubectl rollout status deployment/kserve-controller-manager -n kserve
```

---

## 2 · Serve a model with one object

- A namespace for models. KServe adds an init container to download the model, so use Pod Security `baseline` here rather than `restricted`:

```bash
kubectl create namespace ml
kubectl label namespace ml pod-security.kubernetes.io/enforce=baseline
```

- Read [`02-iris.yaml`](02-iris.yaml): a format, a storage location, resources, scaling limits. No image, no port, no probes.

```bash
kubectl apply -f 02-iris.yaml
kubectl get inferenceservice -n ml -w
```

- `READY True` after 1–3 minutes (Ctrl+C). The first time, the sklearn server image must be pulled.
- What KServe created from it:

```bash
kubectl get deploy,rs,pod,svc,hpa,ingress -n ml
```

- One `InferenceService` → Deployment, Pods, Service, HPA, Ingress: the same objects you wrote by hand for the voting app in lab 1.
- Inside the Pod:

```bash
POD=$(kubectl get pod -n ml -l serving.kserve.io/inferenceservice=iris -o jsonpath='{.items[0].metadata.name}')
kubectl get pod $POD -n ml -o jsonpath='{.spec.initContainers[*].name}{" | "}{.spec.containers[*].name}{" | "}{.spec.containers[0].image}{"\n"}'
kubectl logs $POD -n ml -c storage-initializer
kubectl logs $POD -n ml -c kserve-container --tail=10
```

- `storage-initializer` downloaded the model from Google Cloud Storage to `/mnt/models`; `kserve-container` (from the `kserve-sklearnserver` runtime) loaded it.

---

## 3 · Ask the model

- KServe made an Ingress for HAProxy, host `iris-ml.example.com` (`<name>-<namespace>.example.com`):

```bash
kubectl get inferenceservice iris -n ml
kubectl get ingress -n ml
echo "127.0.0.1 iris-ml.example.com" | sudo tee -a /etc/hosts
```

- Is the model loaded?

```bash
curl -s http://iris-ml.example.com/v1/models/iris; echo
```

- Read [`iris-input.json`](iris-input.json): 3 flowers, 4 measurements each. Predict:

```bash
curl -s -H "Content-Type: application/json" -d @iris-input.json http://iris-ml.example.com/v1/models/iris:predict; echo
```

- `{"predictions":[1,1,0]}`: versicolor, versicolor, setosa. The model's answer, over HTTP, with no code written.
- The same model through the **v2 (Open Inference) protocol** ([`iris-input-v2.json`](iris-input-v2.json)), typed tensors:

```bash
curl -s http://iris-ml.example.com/v2/models/iris; echo
curl -s -H "Content-Type: application/json" -d @iris-input-v2.json http://iris-ml.example.com/v2/models/iris/infer; echo
```

- The same request format works against NVIDIA Triton and other v2 servers: clients do not change when the runtime does.

---

## 4 · Autoscaling the model

- KServe set up a HorizontalPodAutoscaler (lab 2's metrics-server provides the CPU numbers):

```bash
kubectl get hpa -n ml
```

- Load: a busy loop of predictions in a Pod inside the cluster (leave it running):

```bash
kubectl run load -n ml --image=nicolaka/netshoot:v0.13 --restart=Never -- sh -c '
  BODY="{\"instances\": [[6.8,2.8,4.8,1.4],[6.0,3.4,4.5,1.6]]}"
  while true; do
    for i in $(seq 1 20); do curl -s -o /dev/null -H "Content-Type: application/json" -d "$BODY" http://iris-predictor.ml/v1/models/iris:predict & done
    wait
  done'
```

- Watch it scale (1–3 minutes), then stop the load:

```bash
kubectl get hpa,pods -n ml -w
```

```bash
kubectl delete pod load -n ml
```

- After the load stops, the HPA scales back to `minReplicas` (about 5 minutes).
- Change scaling or resources: edit the InferenceService, and KServe updates the Deployment and HPA (lab 5: one owner):

```bash
kubectl patch inferenceservice iris -n ml --type merge -p '{"spec":{"predictor":{"minReplicas":2}}}'
kubectl get deploy,hpa -n ml
```

---

## 5 · A new model version

- A rollout is a change to the object: a new `storageUri` (a retrained model), and KServe rolls the Deployment like any other:

```bash
kubectl patch inferenceservice iris -n ml --type merge -p '{"spec":{"predictor":{"model":{"storageUri":"gs://kfserving-examples/models/sklearn/1.0/model-2"}}}}'
kubectl rollout status deploy/iris-predictor -n ml
curl -s -H "Content-Type: application/json" -d @iris-input.json http://iris-ml.example.com/v1/models/iris:predict; echo
```

- The new Pods download and load the new file before the old ones stop (rolling update, readiness checks): no downtime.
- If the new location is wrong, the new Pod's `storage-initializer` fails and the old Pods keep serving: check with `kubectl get pods -n ml` and `kubectl describe inferenceservice iris -n ml`.
- For traffic splitting by percentage between model versions, use Knative mode (`canaryTrafficPercent`) or a mesh (lab 6).

---

## 6 · Where this goes next

- **LLMs**: the same object with `modelFormat: huggingface` and a Hugging Face model id (`storageUri: hf://...`) serves an LLM with vLLM, OpenAI-compatible API, on GPU nodes (`resources.limits: nvidia.com/gpu: 1`)
- **InferenceGraph**: chain models (a classifier then a specialist model)
- **Transformer**: pre-processing in front of the model (for example, image bytes → tensor)
- **Model storage from a PVC or an OCI image** (`oci://`): no internet download at start
- **Monitoring**: the model server exposes Prometheus metrics (lab 6's Prometheus can scrape them)

---

## Clean up

```bash
kubectl delete -f 02-iris.yaml
kubectl delete namespace ml
sudo sed -i '/iris-ml.example.com/d' /etc/hosts
```

- To remove KServe itself:

```bash
kubectl delete -f https://github.com/kserve/kserve/releases/download/v0.21.0/kserve-cluster-resources.yaml
kubectl delete -f https://github.com/kserve/kserve/releases/download/v0.21.0/kserve.yaml
```

---

## Checkpoint

- What did you give KServe, and what did it create from that?
- Which container downloads the model, and which one serves it?
- How does KServe know which model server image to use?
- Standard vs Knative mode: what do you lose without Knative?
- v1 vs v2 protocol: why does a standard inference API matter?
- Which earlier labs did this lab rely on (operators, Ingress, metrics-server, cert-manager)?
