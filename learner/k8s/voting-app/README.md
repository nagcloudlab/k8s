
## Install NGINX Ingress Controller


git clone --depth 1 --branch v5.8.2   https://github.com/nginx/kubernetes-ingress.git

cd kubernetes-ingress

kubectl apply -f deployments/common/ns-and-sa.yaml
kubectl apply -f deployments/rbac/rbac.yaml
kubectl apply -f deployments/common/nginx-config.yaml
kubectl apply -f deployments/common/ingress-class.yaml

kubectl apply -f https://raw.githubusercontent.com/nginx/kubernetes-ingress/v5.8.2/deploy/crds.yaml

kubectl apply -f deployments/deployment/nginx-ingress.yaml
kubectl apply -f deployments/service/nodeport.yaml

kubectl -n nginx-ingress rollout status deployment/nginx-ingress --timeout=180s
kubectl -n nginx-ingress get pods,svc
kubectl get ingressclass