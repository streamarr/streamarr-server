#!/usr/bin/env bash
set -euo pipefail

server_image=${STREAMARR_SERVER_IMAGE:?Set STREAMARR_SERVER_IMAGE to the server image under test}
worker_image=${STREAMARR_WORKER_IMAGE:?Set STREAMARR_WORKER_IMAGE to the standalone worker image}
watcher_image=${STREAMARR_LIBRARY_WATCHER_IMAGE:?Set STREAMARR_LIBRARY_WATCHER_IMAGE to the library watcher image}

repository=$(cd "$(dirname "$0")/../../.." && pwd)
kind_bin=${KIND_BIN:-kind}
istioctl_bin=${ISTIOCTL_BIN:-istioctl}
helm_bin=${HELM_BIN:-helm}
gateway_port=${STREAMARR_GATEWAY_PORT:-18080}
runtime=${STREAMARR_EVIDENCE_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/streamarr-nightly.XXXXXX")}
# The client's tokens stay here, outside the evidence directory, and go with the cluster.
client=$(mktemp -d "${TMPDIR:-/tmp}/streamarr-nightly-client.XXXXXX")
cluster="streamarr-nightly-$$"
node="$cluster-control-plane"
gateway="http://127.0.0.1:$gateway_port"
python_image=python:3.13-slim@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7
export KUBECONFIG="$runtime/kubeconfig"
mkdir -p "$runtime"

cleanup() {
  local result=$?
  trap - EXIT
  touch "$client"/viewers/*/stop 2> /dev/null || true
  if [[ -f "$KUBECONFIG" ]]; then
    collect_logs
    "$kind_bin" delete cluster --name "$cluster" >> "$runtime/cleanup.log" 2>&1 || true
    rm -f "$KUBECONFIG"
  fi
  keep_viewer_evidence
  rm -rf "$client"
  echo "Nightly Kubernetes suite evidence: $runtime"
  exit "$result"
}
trap cleanup EXIT

collect_logs() {
  local pod
  mkdir -p "$runtime/logs"
  kubectl get pods -A -o wide > "$runtime/logs/pods.txt" 2>&1 || true
  kubectl -n streamarr get events --sort-by=.lastTimestamp > "$runtime/logs/events.txt" 2>&1 || true
  for pod in $(kubectl -n streamarr get pods -o name 2>/dev/null); do
    kubectl -n streamarr logs "$pod" --all-containers --prefix 2>&1 | nightly redact \
      > "$runtime/logs/${pod#pod/}.log" || true
  done
  gateway_log 2>&1 | nightly redact > "$runtime/logs/gateway-access.log" || true
}

keep_viewer_evidence() {
  local viewer
  for viewer in "$client"/viewers/*; do
    [[ -d $viewer ]] || continue
    mkdir -p "$runtime/viewers/${viewer##*/}"
    cp "$viewer/requests.jsonl" "$runtime/viewers/${viewer##*/}/" 2> /dev/null || true
    nightly redact < "$viewer/player.log" > "$runtime/viewers/${viewer##*/}/player.log" 2> /dev/null || true
  done
}

nightly() {
  python3 "$repository/deploy/kubernetes/test/nightly_suite.py" "$@"
}

gateway_log() {
  kubectl -n istio-system logs deployment/istio-ingressgateway --since=24h
}

step() {
  echo "== $*"
}

passed() {
  echo "PASSED: $* ($((SECONDS - started)) s)" | tee -a "$runtime/results.txt"
  started=$SECONDS
}

start_viewer() {
  local viewer="$client/viewers/$1"
  mkdir -p "$viewer"
  nightly start-viewer --gateway "$gateway" --state "$client/state.json" --viewer "$viewer" > "$viewer/ps"
  nightly play --viewer "$viewer" > "$viewer/player.log" 2>&1 &
  nightly wait-played --viewer "$viewer" --segments 2
}

stop_viewer() {
  touch "$client/viewers/$1/stop"
  nightly stop-viewer --gateway "$gateway" --state "$client/state.json" --viewer "$client/viewers/$1"
}

server_pod_at() {
  kubectl -n streamarr get pods -l app.kubernetes.io/name=streamarr-server \
    -o jsonpath='{range .items[*]}{.status.podIP} {.metadata.name}{"\n"}{end}' | awk -v ip="$1" '$1 == ip { print $2 }'
}

nats_client() {
  kubectl -n streamarr exec -i "nats-client-$1" -- python3 - nats-session streamarr-nats 4222 --expect "$2" \
    < deploy/kubernetes/test/nightly_suite.py
}

create_cluster() {
  step "Creating the kind cluster with Istio's ingress gateway on $gateway"
  cat > "$runtime/kind.yaml" <<EOF
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
nodes:
  - role: control-plane
    extraPortMappings:
      - containerPort: 30080
        hostPort: $gateway_port
        listenAddress: 127.0.0.1
EOF
  "$kind_bin" create cluster --name "$cluster" --kubeconfig "$KUBECONFIG" --config "$runtime/kind.yaml" \
    --image kindest/node:v1.36.4@sha256:099e049362a1526b2db71494e1947aae99bd16290d7c895f2b7ea312e3cbfaed \
    --wait 120s > "$runtime/cluster.log" 2>&1
  # One kind node holds every pod, so the requests must fit a four-CPU runner.
  "$istioctl_bin" install --set profile=default --set tag=1.31.0 \
    --set meshConfig.accessLogFile=/dev/stdout --set meshConfig.accessLogEncoding=JSON \
    --set values.global.proxy.resources.requests.cpu=10m \
    --set components.pilot.k8s.resources.requests.cpu=100m \
    --set components.ingressGateways[0].name=istio-ingressgateway \
    --set components.ingressGateways[0].k8s.resources.requests.cpu=10m \
    --set components.ingressGateways[0].k8s.service.type=NodePort \
    --skip-confirmation > "$runtime/istio-install.log" 2>&1
  kubectl -n istio-system patch service istio-ingressgateway \
    -p '{"spec":{"ports":[{"name":"http2","port":80,"nodePort":30080}]}}' > /dev/null
  docker exec "$node" sh -c \
    'mkdir -p /var/local/streamarr/media /var/local/streamarr/data && chown 1000:1000 /var/local/streamarr/*'
  for image in "$server_image" "$worker_image" "$watcher_image"; do
    "$kind_bin" load docker-image "$image" --name "$cluster" >> "$runtime/images.log" 2>&1
  done
}

install_fixtures() {
  step "Writing the library and starting PostgreSQL and the TMDB stub"
  local postgresql_image
  postgresql_image=$(sed -n '/^  postgres:/,/image:/s/^ *image: *//p' docker-compose.yml)
  python3 deploy/kubernetes/test/prepare-nightly.py fixtures "$runtime" \
    "postgresql_image=$postgresql_image" "python_image=$python_image" "worker_image=$worker_image"
  kubectl create namespace streamarr --save-config > /dev/null
  kubectl -n streamarr create secret generic streamarr-postgresql \
    --from-literal=username=streamarr --from-literal=password="$(openssl rand -hex 16)" > /dev/null
  kubectl -n streamarr create secret generic streamarr-token-signing-key \
    --from-literal=token-signing-key="$(openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 \
      | openssl pkcs8 -topk8 -nocrypt -outform DER | openssl base64 -A)" > /dev/null
  kubectl -n streamarr create configmap tmdb-stub --from-file=deploy/kubernetes/test/tmdb-stub.py > /dev/null
  kubectl -n streamarr create configmap media-fixture --from-file=deploy/kubernetes/test/make-media.sh > /dev/null
  kubectl apply -f "$runtime/fixtures.yaml" > "$runtime/apply.log"
  kubectl -n streamarr wait --for=condition=complete job/media-fixture --timeout=600s
  kubectl -n streamarr rollout status deployment/postgresql --timeout=180s
  kubectl -n streamarr rollout status deployment/tmdb-stub --timeout=180s
}

install_chart() {
  step "Installing the chart with three server instances, two workers, the library watcher and NATS"
  "$helm_bin" dependency update deploy/kubernetes/streamarr > "$runtime/helm.log" 2>&1
  "$helm_bin" template streamarr deploy/kubernetes/streamarr --namespace streamarr \
    --set postgresql.url=jdbc:postgresql://postgresql:5432/streamarr --set server.replicas=3 \
    --set sharedStorage.storageClassName=streamarr-nightly-shared \
    --set-string server.image="$server_image" --set-string worker.image="$worker_image" \
    --set-string libraryWatcher.image="$watcher_image" > "$runtime/chart.yaml"
  # The NATS chart's resources name no namespace.
  kubectl create --dry-run=client -n streamarr -f "$runtime/chart.yaml" -o json > "$runtime/chart-rendered.json"
  python3 deploy/kubernetes/test/prepare-nightly.py chart "$runtime"
  kubectl apply -f "$runtime/chart.json" >> "$runtime/apply.log"
  kubectl -n streamarr rollout status statefulset/streamarr-nats --timeout=300s
  kubectl -n streamarr rollout status deployment/streamarr-server --timeout=600s
  kubectl -n streamarr rollout status deployment/streamarr-transcode-worker --timeout=300s
  kubectl -n streamarr rollout status deployment/streamarr-library-watcher --timeout=300s
}

scenario_one_instance_per_playback_session() {
  step "Scenario 1: a playback session's GraphQL and stream requests reach one server instance"
  start_viewer one-instance
  stop_viewer one-instance
  gateway_log > "$client/gateway.log"
  local upstream
  upstream=$(nightly same-upstream --log "$client/gateway.log" --ps "$(cat "$client/viewers/one-instance/ps")")
  passed "scenario 1: every request with the playback session's ps reached $(server_pod_at "${upstream%:*}")"
}

scenario_worker_has_no_nats_session() {
  step "Scenario 4: a pod with the worker ServiceAccount gets no NATS session"
  local account
  for account in streamarr-server streamarr-transcode-worker; do
    kubectl -n streamarr run "nats-client-$account" --image="$python_image" --restart=Never \
      --overrides="{\"apiVersion\":\"v1\",\"spec\":{\"serviceAccountName\":\"$account\"}}" \
      --command -- sleep infinity > /dev/null
  done
  kubectl -n streamarr wait pod/nats-client-streamarr-server pod/nats-client-streamarr-transcode-worker \
    --for=condition=Ready --timeout=180s > /dev/null
  echo "With the server ServiceAccount:"
  nats_client streamarr-server session
  echo "With the worker ServiceAccount:"
  nats_client streamarr-transcode-worker denied
  kubectl -n streamarr delete pod nats-client-streamarr-server nats-client-streamarr-transcode-worker \
    --wait=false > /dev/null
  passed "scenario 4: the worker ServiceAccount's client got no NATS session"
}

cd "$repository"
started=$SECONDS
create_cluster
install_fixtures
install_chart
nightly bootstrap --gateway "$gateway" --state "$client/state.json"
passed "setup: the cluster, the chart and the library are ready"
scenario_one_instance_per_playback_session
scenario_worker_has_no_nats_session
echo "GREEN: the nightly Kubernetes suite passed in $SECONDS s"
