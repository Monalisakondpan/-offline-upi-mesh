#!/usr/bin/env bash
# Deploy the whole system to the current kubectl context:
#   Docker Desktop (Settings -> Kubernetes -> Enable) or a kind cluster.
#
#   ./k8s/deploy.sh            build images, install metrics-server, create secrets, apply, wait
#   ./k8s/deploy.sh --no-build skip the image builds
#
# Then open http://localhost:8090 (Docker Desktop), or
#   kubectl -n upimesh port-forward svc/gateway 8090:8090
# Remove everything:  kubectl delete namespace upimesh
set -euo pipefail
cd "$(dirname "$0")/.."

NS=upimesh
METRICS_SERVER=v0.9.1
CONTEXT=$(kubectl config current-context)
echo "==> Deploying to context: $CONTEXT"

# 1. Images (Docker Desktop's Kubernetes uses the local Docker images directly;
#    kind needs them loaded into its node).
IMAGES=(upimesh/payment-service:local upimesh/mesh-simulator:local upimesh/notification-service:local upimesh/ai-assistant:local)
if [[ "${1:-}" != "--no-build" ]]; then
  echo "==> Building images"
  docker build -q -t upimesh/payment-service:local .
  docker build -q -t upimesh/mesh-simulator:local -f Dockerfile services/mesh-simulator
  docker build -q -t upimesh/notification-service:local -f Dockerfile services/notification-service
  docker build -q -t upimesh/ai-assistant:local -f services/ai-assistant/Dockerfile .
fi
if [[ "$CONTEXT" == kind-* ]]; then
  kind load docker-image --name "${CONTEXT#kind-}" "${IMAGES[@]}"
fi

# 2. metrics-server: the HorizontalPodAutoscaler needs CPU numbers from it.
#    Local clusters use self-signed kubelet certificates, hence --kubelet-insecure-tls.
if ! kubectl -n kube-system get deployment metrics-server >/dev/null 2>&1; then
  echo "==> Installing metrics-server $METRICS_SERVER"
  kubectl apply -f "https://github.com/kubernetes-sigs/metrics-server/releases/download/$METRICS_SERVER/components.yaml"
  kubectl -n kube-system patch deployment metrics-server --type=json \
    -p='[{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"--kubelet-insecure-tls"}]'
fi

# 3. Secrets, created once and then kept (new random values would lock the
#    database out of its own data, and old packets would become undecryptable).
kubectl apply -f k8s/namespace.yaml
if ! kubectl -n "$NS" get secret upimesh-secrets >/dev/null 2>&1; then
  echo "==> Creating secrets (random)"
  kubectl -n "$NS" create secret generic upimesh-secrets \
    --from-literal=JWT_SECRET="$(openssl rand -hex 32)" \
    --from-literal=DB_PASSWORD="$(openssl rand -hex 16)" \
    --from-literal=RABBITMQ_PASSWORD="$(openssl rand -hex 16)"
fi
if ! kubectl -n "$NS" get secret bank-keys >/dev/null 2>&1; then
  echo "==> Creating the bank's RSA keypair"
  tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$tmp/server-private.pem" 2>/dev/null
  openssl pkey -in "$tmp/server-private.pem" -pubout -out "$tmp/server-public.pem"
  kubectl -n "$NS" create secret generic bank-keys \
    --from-file="$tmp/server-private.pem" --from-file="$tmp/server-public.pem"
fi

# 4. Everything else
echo "==> Applying manifests"
kubectl apply -k k8s

# 5. Wait until it all runs
echo "==> Waiting for rollouts"
for s in statefulset/postgres statefulset/rabbitmq deployment/redis \
         deployment/payment-service deployment/settlement-worker \
         deployment/mesh-simulator deployment/notification-service deployment/ai-assistant \
         deployment/gateway; do
  kubectl -n "$NS" rollout status "$s" --timeout=300s
done
kubectl -n "$NS" get pods -o wide
echo "==> Ready: http://localhost:8090 (or: kubectl -n $NS port-forward svc/gateway 8090:8090)"
