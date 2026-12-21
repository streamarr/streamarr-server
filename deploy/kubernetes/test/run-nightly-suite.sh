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
cluster="streamarr-nightly-$(openssl rand -hex 6)"
node="$cluster-control-plane"
gateway="http://127.0.0.1:$gateway_port"
python_image=python:3.13-slim@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7
export KUBECONFIG="$client/kubeconfig"
mkdir -p "$runtime"
gateway_service_port=80
web_settings=()
web_image=${STREAMARR_WEB_IMAGE:-}
test_image=${STREAMARR_TEST_WEB_IMAGE:-}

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
  nightly start-viewer --gateway "$gateway" --state "$client/state.json" --viewer "$viewer" "${@:2}" > "$viewer/ps"
  nightly play --viewer "$viewer" > "$viewer/player.log" 2>&1 &
  echo "$!" > "$viewer/player.pid"
  nightly wait-played --viewer "$viewer" --segments 2
}

# Stops the viewer's player and requires that it exits without a failure.
stop_player() {
  touch "$client/viewers/$1/stop"
  if ! wait "$(cat "$client/viewers/$1/player.pid")"; then
    echo "FAILED: the player of $1 failed. See its player.log."
    return 1
  fi
}

# Stops the viewer's player, then ends the playback session.
stop_viewer() {
  stop_player "$1" || return
  nightly stop-viewer --gateway "$gateway" --state "$client/state.json" --viewer "$client/viewers/$1"
}

check_viewer() {
  local counts
  nightly wait-played --viewer "$client/viewers/$1" --segments 3
  counts=$(nightly check-viewer --viewer "$client/viewers/$1")
  echo "$1 requests: $counts"
}

# Prints the address of the server instance that served the viewer's latest stream request.
holder() {
  gateway_log > "$client/gateway.log" || return
  nightly holder --log "$client/gateway.log" --ps "$(cat "$client/viewers/$1/ps")"
}

# Saves the gateway access log once the given nightly command reads it without a failure.
read_gateway_log() {
  local deadline=$((SECONDS + 60))
  until gateway_log > "$client/gateway.log" &&
    nightly "$@" --log "$client/gateway.log" 2> "$client/gateway-log-read.txt"; do
    if ((SECONDS > deadline)); then
      echo "FAILED: the gateway access log lacks what nightly $1 reads after 60 s:" >&2
      cat "$client/gateway-log-read.txt" >&2
      return 1
    fi
    sleep 2
  done
}

server_pod_at() {
  kubectl -n streamarr get pods -l app.kubernetes.io/name=streamarr-server \
    -o jsonpath='{range .items[*]}{.status.podIP} {.metadata.name}{"\n"}{end}' | awk -v ip="$1" '$1 == ip { print $2 }'
}

# Prints one line per FFmpeg process on the workers: the worker pod and the job attempt it runs.
job_attempts() {
  local pods pod
  pods=$(kubectl -n streamarr get pods -l app.kubernetes.io/name=streamarr-transcode-worker -o name) || return
  for pod in $pods; do
    kubectl -n streamarr exec "$pod" -c worker -- sh -c 'for process in /proc/[0-9]*; do
        case "$(tr "\0" " " < "$process/cmdline" 2> /dev/null)" in ffmpeg*)
          tr "\0" "\n" < "$process/environ" | sed -n "s/^STREAMARR_JOB_ATTEMPT_ID=//p" ;;
        esac
      done' | sed "s|^|${pod#pod/} |" || return
  done
}

# Waits until the workers run one FFmpeg process per viewer and each viewer's stream shows one running worker.
wait_for_one_encode_per_viewer() {
  local deadline=$((SECONDS + 180))
  until one_encode_per_viewer "$@"; do
    if ((SECONDS > deadline)); then
      echo "FAILED: after 180 s, the viewers $* have these encodes and running workers:"
      cat "$runtime/job-attempts.txt" "$runtime/active-streams.txt"
      return 1
    fi
    sleep 5
  done
  echo "Each of the viewers $* has one encode:" && cat "$runtime/job-attempts.txt" "$runtime/active-streams.txt"
}

one_encode_per_viewer() {
  local processes
  processes=$(job_attempts | tee "$runtime/job-attempts.txt" | wc -l) || return
  nightly one-worker-each --gateway "$gateway" --state "$client/state.json" --folder "$client/viewers" "$@" \
    > "$runtime/active-streams.txt" 2>&1 && ((processes == $#))
}

nats_client() {
  kubectl -n streamarr exec -i "nats-client-$1" -- python3 - nats-session streamarr-nats 4222 --expect "$2" \
    < deploy/kubernetes/test/nightly_suite.py
}

configure_web() {
  : "${STREAMARR_WEB_DIR:?Set STREAMARR_WEB_DIR to the matching built web checkout}"
  : "${STREAMARR_WEB_REVISION:?Set STREAMARR_WEB_REVISION from images.json}"
  if [[ ! $STREAMARR_WEB_REVISION =~ ^[0-9a-f]{40}$ || ! -f $STREAMARR_WEB_DIR/dist/_headers ]]; then
    echo "Build the exact webRevision before running the browser suite" >&2
    return 1
  fi
  if [[ -n $web_image ]]; then
    if [[ -n $test_image || ! $web_image =~ ^streamarr/streamarr-web@sha256:[0-9a-f]{64}$ ]]; then
      echo "Set only STREAMARR_WEB_IMAGE from images.json or STREAMARR_TEST_WEB_IMAGE" >&2
      return 1
    fi
  else
    : "${test_image:?Set STREAMARR_WEB_IMAGE or a local STREAMARR_TEST_WEB_IMAGE}"
    if [[ $(docker image inspect "$test_image" --format '{{index .Config.Labels "org.opencontainers.image.revision"}}') != "$STREAMARR_WEB_REVISION" ]]; then
      echo "Web image revision does not match STREAMARR_WEB_REVISION" >&2
      return 1
    fi
  fi
  gateway_service_port=443
  gateway="https://streamarr.localhost:$gateway_port"
  export DEPLOYMENT_ORIGIN="$gateway"
}

install_web_credential() (
  cd "$client"
  openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 1 -subj /CN=Streamarr-Test-CA \
    -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign,cRLSign \
    -addext subjectKeyIdentifier=hash 2>/dev/null
  openssl req -newkey rsa:2048 -nodes -keyout tls.key -out tls.csr -subj /CN=streamarr.localhost 2>/dev/null
  openssl x509 -req -in tls.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out tls.crt -days 1 \
    -extfile <(printf '%s\n' subjectAltName=DNS:streamarr.localhost authorityKeyIdentifier=keyid \
      basicConstraints=CA:FALSE extendedKeyUsage=serverAuth)
  kubectl -n istio-system create secret tls streamarr-tls --key=tls.key --cert=tls.crt
)

prepare_web() {
  install_web_credential
  if [[ -n $test_image ]]; then
    # Resolve the imported manifest inside this node. This digest name exists only in the test cluster.
    local ref digest
    "$kind_bin" load docker-image "$test_image" --name "$cluster" >> "$runtime/images.log" 2>&1
    ref=$(docker exec "$node" crictl inspecti "$test_image" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"]["repoTags"][0])')
    digest=$(docker exec "$node" ctr -n k8s.io images ls | awk -v ref="$ref" '$1 == ref {print $3}')
    web_image="registry.test/streamarr/streamarr-web@$digest"
    docker exec "$node" ctr -n k8s.io images tag "$ref" "$web_image" >> "$runtime/images.log"
  else
    web_image=$(python3 deploy/kubernetes/test/import-web-image.py "$node")
  fi
  web_settings=(--set web.enabled=true --set-string web.image="$web_image"
    --set-string web.revision="$STREAMARR_WEB_REVISION" --set-string publicUrl="$gateway"
    --set-string 'gateway.hosts={streamarr.localhost}' --set-string gateway.credentialName=streamarr-tls)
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
    -p "{\"spec\":{\"ports\":[{\"port\":$gateway_service_port,\"nodePort\":30080}]}}" > /dev/null
  docker exec "$node" sh -c \
    'mkdir -p /var/local/streamarr/media /var/local/streamarr/data && chown 1000:1000 /var/local/streamarr/*'
  if [[ $gateway_service_port == 443 ]]; then
    prepare_web
  fi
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
  "$helm_bin" template streamarr deploy/kubernetes/streamarr --namespace streamarr \
    --values deploy/kubernetes/test/nightly-values.yaml \
    --set-string server.image="$server_image" --set-string worker.image="$worker_image" \
    --set-string libraryWatcher.image="$watcher_image" "${web_settings[@]}" > "$runtime/chart.yaml"
  # The NATS chart's resources name no namespace.
  kubectl create --dry-run=client -n streamarr -f "$runtime/chart.yaml" -o json > "$runtime/chart-rendered.json"
  python3 deploy/kubernetes/test/prepare-nightly.py chart "$runtime"
  kubectl apply -f "$runtime/chart.json" >> "$runtime/apply.log"
  kubectl -n streamarr rollout status statefulset/streamarr-nats --timeout=300s
  kubectl -n streamarr rollout status deployment/streamarr-server --timeout=600s
  kubectl -n streamarr rollout status deployment/streamarr-transcode-worker --timeout=300s
  kubectl -n streamarr rollout status deployment/streamarr-library-watcher --timeout=300s
}

scenario_web() {
  step "Serving first-run setup, pairing and subscriptions through the HTTPS gateway"
  docker exec "$node" mkdir -p /var/local/streamarr/media/test
  kubectl -n streamarr scale deployment/streamarr-transcode-worker --replicas=0
  kubectl -n streamarr wait --for=delete pods -l app.kubernetes.io/name=streamarr-transcode-worker --timeout=180s
  # The playback suite already created its ServerAdmin. Start the browser on a fresh database.
  kubectl -n streamarr exec deployment/postgresql -- createdb -U streamarr browser
  kubectl -n streamarr set env deployment/streamarr-server AUTH_ACCESS_TOKEN_TTL=45s \
    SPRING_DATASOURCE_URL=jdbc:postgresql://postgresql:5432/browser
  kubectl -n streamarr rollout status deployment/streamarr-server --timeout=600s
  kubectl -n streamarr rollout status deployment/streamarr-web --timeout=180s
  python3 deploy/kubernetes/test/gateway_suite.py -v WebTests ApiTests
  (
    cd "$STREAMARR_WEB_DIR"
    NODE_EXTRA_CA_CERTS="$client/ca.pem" DEPLOYMENT_LIBRARY=/media/test bash e2e/image/deployment.sh
  )
  passed "browser setup, security, subscriptions and device pairing"

  step "Checking the API while the web container is unavailable"
  kubectl -n streamarr scale deployment/streamarr-web --replicas=0
  kubectl -n streamarr wait --for=delete pods -l app.kubernetes.io/name=streamarr-web --timeout=120s
  python3 deploy/kubernetes/test/gateway_suite.py -v OutageTests
  kubectl -n streamarr scale deployment/streamarr-web --replicas=1
  kubectl -n streamarr rollout status deployment/streamarr-web --timeout=180s
  python3 deploy/kubernetes/test/gateway_suite.py -v WebTests
  passed "independent API routing and web recovery"
}

scenario_one_instance_per_playback_session() {
  step "Scenario 1: a playback session's GraphQL and stream requests reach one server instance"
  start_viewer one-instance
  STREAMARR_VIEWER_DIR="$client/viewers/one-instance" python3 deploy/kubernetes/test/gateway_suite.py -v StreamTests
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

scenario_rolling_update() {
  step "Scenario 2: playback continues through a rolling update with the same server image"
  local replaced viewer
  start_viewer rolling-1
  start_viewer rolling-2
  job_attempts > "$runtime/job-attempts-before-update.txt"
  replaced=$(kubectl -n streamarr get pods -l app.kubernetes.io/name=streamarr-server -o name)
  kubectl -n streamarr rollout restart deployment/streamarr-server > /dev/null
  kubectl -n streamarr rollout status deployment/streamarr-server --timeout=900s
  # shellcheck disable=SC2086 # One pod name per word.
  kubectl -n streamarr wait --for=delete $replaced --timeout=180s
  for viewer in rolling-1 rolling-2; do
    check_viewer "$viewer"
  done
  wait_for_one_encode_per_viewer rolling-1 rolling-2
  if grep -qxF -f "$runtime/job-attempts-before-update.txt" "$runtime/job-attempts.txt"; then
    echo "FAILED: a job attempt from before the update still runs" && return 1
  fi
  for viewer in rolling-1 rolling-2; do
    stop_viewer "$viewer"
  done
  passed "scenario 2: playback continued and each viewer has one encode"
}

scenario_server_instance_fails() {
  step "Scenarios 3 and 6: a server pod is deleted with no grace period while a worker encodes for it and another"
  place_viewers_for_failure
  local failed viewer attempt current
  failed=$(cat "$runtime/failure/holder")
  echo "Deleting $(server_pod_at "$failed") at $failed"
  kubectl -n streamarr delete pod "$(server_pod_at "$failed")" --grace-period=0 --force > /dev/null 2>&1
  while read -r viewer <&3; do
    check_viewer "$viewer"
    current=$(holder "$viewer")
    if [[ -z $current || $current == "$failed" ]]; then
      echo "FAILED: $viewer plays from '$current', not from another server instance than $failed" && return 1
    fi
  done 3< "$runtime/failure/moved"
  passed "scenario 3: another server instance started each moved stream session again"
  job_attempts > "$runtime/job-attempts.txt"
  while read -r viewer attempt <&3; do
    check_viewer "$viewer"
    if ! grep -q " $attempt\$" "$runtime/job-attempts.txt"; then
      echo "FAILED: $viewer's job attempt $attempt ended" && return 1
    fi
    stop_viewer "$viewer"
  done 3< "$runtime/failure/others"
  passed "scenario 6: the job attempts for the other server instances continued"
}

# Starts a viewer on each of the 3 server instances. With 2 workers, one worker encodes for two of them.
place_viewers_for_failure() {
  local count=0 key before after address
  mkdir -p "$runtime/failure"
  : > "$runtime/failure/placements"
  nightly probe-routes --gateway "$gateway" --count 30 > "$client/keys"
  read_gateway_log routes --keys "$client/keys" > "$client/routes"
  nightly keys-per-server --routes "$client/routes" --servers 3 > "$client/failure-keys"
  while read -r key <&3; do
    count=$((count + 1))
    before=$(job_attempts)
    start_viewer "failure-$count" --ps "$key"
    address=$(holder "failure-$count")
    after=$(job_attempts)
    echo "failure-$count $address $(grep -vxF -- "$before" <<< "$after" || true)" | tee -a "$runtime/failure/placements"
  done 3< "$client/failure-keys"
  nightly choose-failure --placements "$runtime/failure/placements" --folder "$runtime/failure"
  if [[ ! -f "$runtime/failure/holder" ]]; then
    echo "FAILED: no worker encoded for two server instances" && return 1
  fi
}

scenario_controls_after_move() {
  step "Scenario 5: the controls of a playback session that moved work"
  local viewer ps key subscribed
  viewer=$(head -n 1 "$runtime/failure/moved")
  ps=$(cat "$client/viewers/$viewer/ps")
  # A replacement Pod joins the ring hash once it's ready, and can take keys from the other Pods.
  kubectl -n streamarr rollout status deployment/streamarr-server --timeout=600s
  nightly probe-routes --gateway "$gateway" --count 30 --key "$ps" > "$client/keys"
  read_gateway_log routes --keys "$client/keys" > "$client/routes"
  key=$(nightly key-apart --routes "$client/routes" --from "$ps")
  # A stream request starts the stream session again on the server instance that the ps now reaches.
  nightly wait-played --viewer "$client/viewers/$viewer" --segments 1
  stop_player "$viewer"
  nightly control-viewer --gateway "$gateway" --state "$client/state.json" --viewer "$client/viewers/$viewer" \
    --subscription-ps "$key"
  read_gateway_log upgraded --ps "$key"
  subscribed=$(nightly subscription-apart --log "$client/gateway.log" --subscription-ps "$key" --ps "$ps")
  passed "scenario 5: the track switches and timeline reports worked, the subscription on" \
    "$(server_pod_at "$subscribed") got the audio switch, and playback stopped"
}

write_changing_film() {
  docker exec "$node" sh -c "cat /var/local/streamarr/media/staging/changing-$1.mkv \
    > '/var/local/streamarr/media/movies/Changing Film (2024)/Changing Film (2024).mkv'"
}

scenario_file_changes() {
  step "Scenario 7: the library shows the final state of a file that changed several times"
  write_changing_film 1
  nightly wait-chapter --gateway "$gateway" --state "$client/state.json" --title "Changing Film" --chapter "Version 1"
  write_changing_film 2
  # Past the watcher's stabilization period, so the watcher reports each change.
  sleep 6
  write_changing_film 3
  nightly wait-chapter --gateway "$gateway" --state "$client/state.json" --title "Changing Film" --chapter "Version 3"
  passed "scenario 7: the library shows the file's final version"
}

cd "$repository"
started=$SECONDS
if [[ -n $web_image$test_image${STREAMARR_WEB_REVISION:-}${STREAMARR_WEB_DIR:-} ]]; then
  configure_web
fi
"$helm_bin" dependency update deploy/kubernetes/streamarr > "$runtime/helm.log" 2>&1
create_cluster
install_fixtures
install_chart
if [[ $gateway_service_port == 443 ]]; then
  export SSL_CERT_FILE="$client/ca.pem"
fi
nightly bootstrap --gateway "$gateway" --state "$client/state.json"
passed "setup: the cluster, the chart and the library are ready"
scenario_one_instance_per_playback_session
scenario_worker_has_no_nats_session
scenario_rolling_update
scenario_server_instance_fails
scenario_controls_after_move
scenario_file_changes
if [[ $gateway_service_port == 443 ]]; then
  scenario_web
fi
echo "GREEN: the nightly Kubernetes suite passed in $SECONDS s"
