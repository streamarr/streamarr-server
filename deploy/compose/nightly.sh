#!/usr/bin/env bash
set -euo pipefail

: "${WEB_SOURCE:?Set WEB_SOURCE to the absolute path of the built web revision}"
: "${STREAMARR_SERVER_IMAGE:?Build the server under test first}"
: "${STREAMARR_WEB_REVISION:?Select a web revision first}"

work=$(mktemp -d)
export STREAMARR_TLS_DIR=$work STREAMARR_MEDIA_PATH=$work/media STREAMARR_DATA_PATH=
export NODE_EXTRA_CA_CERTS=$work/ca.crt
mkdir -p "$STREAMARR_MEDIA_PATH/test"
bash deploy/compose/test-tls.sh "$work"
port=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
export STREAMARR_HTTPS_PORT=127.0.0.1:$port STREAMARR_BASE_URL=https://localhost:$port

project=nightly-${work##*.}
project=${project,,}
phase=startup
registry=
repository=
files=(-f docker-compose.yml -f deploy/compose/browser.yml)
compose() {
  docker compose -p "$project" --env-file worker-image.env --env-file .env.example "${files[@]}" "$@"
}
evidence() {
  local outcome=$1 dir=$work/$phase
  mkdir -p "$dir"
  if [[ $phase == playback ]]; then
    # Surefire starts its own project. Ignore files left by an earlier local run.
    local file
    for file in target/nightly-compose/compose.log target/surefire-reports/TEST-com.streamarr.server.compose.NightlyComposeTest.xml; do
      if [[ $file -nt $work/ca.crt ]]; then
        cp "$file" "$dir/"
      fi
    done
    python3 deploy/compose/evidence.py "$phase" "$outcome" "$dir" target/compose-evidence &&
      cat target/compose-evidence/playback.txt
    return
  fi
  if [[ $phase == web || $phase == proxy ]]; then
    compose cp streamarr-server:/tmp/browser-access.log "$dir/access.log" || true
    if [[ -d "$WEB_SOURCE/test-results" ]]; then
      find "$WEB_SOURCE/test-results" -name error-context.md -type f -exec mv {} "$dir/error-context.md" \;
    fi
  fi
  compose logs --no-color | python3 deploy/compose/evidence.py "$phase" "$outcome" "$dir" target/compose-evidence
}

cleanup() {
  local result=$?
  set +e
  if (( result != 0 )); then
    evidence failed
  fi
  compose down --volumes
  if [[ -n $registry ]]; then
    docker stop "$registry"
  fi
  if [[ -n $repository ]]; then
    for tag in original alternate; do
      if docker image inspect "$repository:$tag" >/dev/null 2>&1; then
        docker image rm "$repository:$tag"
      fi
    done
  fi
  if docker network inspect "$project-registry" >/dev/null 2>&1; then
    docker network rm "$project-registry"
  fi
  rm -rf "$work"
}
trap cleanup EXIT

# The hosted build uses Docker's classic image store. A local build has no pullable manifest
# digest there. Use a disposable registry on loopback for the two test-only images.
docker network create "$project-registry" >/dev/null
registry=$(docker run --rm -d --network "$project-registry" -p 127.0.0.1::5000 \
  registry:3@sha256:5899cc96578f6bebce9d7cf8a910ced5f15b42ca5914544d2552ba8e89cfb92a)
address=$(docker port "$registry" 5000/tcp)
[[ $address =~ ^127\.0\.0\.1:[0-9]+$ ]]
repository="$address/$project"

fixture_image() {
  local tag=$1 digest
  shift
  docker build -q -t "$repository:$tag" "$@" >&2 || return 1
  docker push -q "$repository:$tag" >&2 || return 1
  # Cached images can carry digests from other projects. Resolve this registry's tag.
  digest=$(docker buildx imagetools inspect --format '{{.Manifest.Digest}}' "$repository:$tag") || return 1
  [[ $digest =~ ^sha256:[0-9a-f]{64}$ ]] || { echo 'Missing fixture digest' >&2; return 1; }
  docker pull -q "$repository@$digest" >&2 || return 1
  printf '%s@%s\n' "$repository" "$digest"
}

unset NIGHTLY_WEB_REPOSITORY
if [[ ${STREAMARR_BUILD_TEST_WEB:-} == true ]]; then
  [[ -z ${STREAMARR_WEB_IMAGE:-} ]] || { echo 'Cannot replace a selected release' >&2; exit 1; }
  STREAMARR_WEB_IMAGE=$(fixture_image original --label "org.opencontainers.image.revision=$STREAMARR_WEB_REVISION" "$WEB_SOURCE")
  export STREAMARR_WEB_IMAGE
  export NIGHTLY_WEB_REPOSITORY=$repository
fi
: "${STREAMARR_WEB_IMAGE:?Set STREAMARR_WEB_IMAGE from images.json}"
platform=()
if [[ -n ${DOCKER_DEFAULT_PLATFORM:-} ]]; then
  platform=(--platform "$DOCKER_DEFAULT_PLATFORM")
fi
label=$(docker image inspect "${platform[@]}" --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$STREAMARR_WEB_IMAGE")
[[ $label == "$STREAMARR_WEB_REVISION" ]] || { echo 'Wrong web image revision' >&2; exit 1; }

ready() {
  curl --silent --show-error --fail --retry 60 --retry-delay 1 --retry-all-errors \
    --retry-max-time 120 --max-time 5 --cacert "$NODE_EXTRA_CA_CERTS" "$STREAMARR_BASE_URL/api/auth/status" -o /dev/null
}

replace_web() (
  printf 'STREAMARR_WEB_IMAGE=%s\nSTREAMARR_WEB_REVISION=%s\n' "$1" "$STREAMARR_WEB_REVISION" > "$work/web.env"
  unset STREAMARR_WEB_IMAGE STREAMARR_WEB_REVISION
  compose --env-file "$work/web.env" up -d --no-deps web
)

browser() {
  phase=$1
  mkdir -p "$work/$phase"
  compose up -d "$1"
  ready
  python3 deploy/compose/test_web.py -v
  curl --silent --show-error --cacert "$NODE_EXTRA_CA_CERTS" \
    "$STREAMARR_BASE_URL/api/stream/test/source.mp4?ps=test&t=private-probe" -o /dev/null
  compose logs --no-color web > "$work/web.log"
  test -s "$work/web.log"
  if grep -qE 'private-probe|/api/stream/' "$work/web.log"; then
    echo 'Caddy logged a stream URL' >&2
    exit 1
  fi
  (cd "$WEB_SOURCE" && DEPLOYMENT_ORIGIN=$STREAMARR_BASE_URL DEPLOYMENT_LIBRARY=/media/test \
    bash e2e/image/deployment.sh) >"$work/$phase/playwright.log" 2>&1
  evidence passed
  echo "Deployment suite passed through $phase"
}

reject() {
  if compose run --no-deps --rm -T web caddy version > "$work/start.log" 2>&1; then
    echo "Unexpectedly accepted $1" >&2
    exit 1
  fi
  grep -F "$1" "$work/start.log"
}

python3 deploy/compose/test_configuration.py -v
# Exercise Compose's own interpolation and startup, including a database without either image.
(
  unset STREAMARR_WEB_IMAGE STREAMARR_WEB_REVISION STREAMARR_WORKER_IMAGE STREAMARR_BASE_URL
  docker compose -p "$project" --env-file .env.example "${files[@]}" up -d --wait postgres
)
STREAMARR_BASE_URL=https://localhost compose run --no-deps --rm -T web caddy version
STREAMARR_BASE_URL=https://localhost:443 reject 'omit :443'
long_label=$(printf '%064d' 0)
long_name=$(printf 'a%.0s' {1..63})
for origin in '' http://localhost https://localhost/app https://Example.org "https://$long_label.example"; do
  STREAMARR_BASE_URL=$origin reject 'HTTPS origin with a lowercase DNS hostname and no path'
done
STREAMARR_BASE_URL=https://localhost:65536 reject 'Invalid STREAMARR_BASE_URL port'
STREAMARR_BASE_URL="https://$long_name.$long_name.$long_name.$long_name" reject 'hostname exceeds 253 characters'
STREAMARR_TLS_DIR="$work/missing" reject 'tls.'
STREAMARR_WEB_IMAGE= reject 'scratch'
STREAMARR_WEB_REVISION= reject 'STREAMARR_WEB_REVISION'
STREAMARR_WEB_REVISION=invalid reject 'STREAMARR_WEB_REVISION'

# Verify the served bytes against the selected image even if rebuilding the web bundle
# on a different machine generates different asset names.
export EXPECTED_WEB_FILES=$work/release
mkdir "$EXPECTED_WEB_FILES"
for file in index.html sw.js renewal-worker.js; do
  docker run --rm --network none --read-only --cap-drop ALL --entrypoint /bin/cat \
    "$STREAMARR_WEB_IMAGE" "/srv/$file" > "$EXPECTED_WEB_FILES/$file"
done
cp "$WEB_SOURCE/dist/_headers" "$EXPECTED_WEB_FILES/_headers"

browser web

# A distinguishable second release confined to this project.
phase=upgrade
alternate=$work/alternate
mkdir "$alternate"
cp -R "$WEB_SOURCE"/{dist,Dockerfile,deploy} "$alternate"
printf '\n<!-- upgrade fixture -->\n' >> "$alternate/dist/index.html"
for script in sw.js renewal-worker.js; do
  printf '\n// upgrade fixture\n' >> "$alternate/dist/$script"
done
sed -i '/Content-Security-Policy:/s/$/; report-to upgrade/' "$alternate/dist/_headers"
upgrade=$(fixture_image alternate "$alternate")
(
  files=(-f docker-compose.yml)
  STREAMARR_WEB_IMAGE=$upgrade reject 'Use the streamarr/streamarr-web Docker Hub repository'
)
STREAMARR_WEB_IMAGE=$repository:alternate reject 'Pin STREAMARR_WEB_IMAGE'
NIGHTLY_WEB_REPOSITORY=$repository replace_web "$upgrade"
ready
EXPECTED_WEB_FILES=$alternate/dist python3 deploy/compose/test_web.py -v
phase=rollback
replace_web "$STREAMARR_WEB_IMAGE"
ready
python3 deploy/compose/test_web.py -v
compose down --volumes

files+=(-f deploy/compose/proxy.yml -f deploy/compose/test-proxy.yml)
browser proxy
compose down --volumes

phase=playback
keytool -importcert -noprompt -alias nightly -file "$NODE_EXTRA_CA_CERTS" \
  -keystore "$work/trust" -storepass changeit
# Maven still needs its normal trust roots to resolve dependencies on a fresh runner.
# Only the forked Surefire JVM connects to the disposable HTTPS origin.
printf 'javax.net.ssl.trustStore=%s\njavax.net.ssl.trustStorePassword=changeit\n' "$work/trust" > "$work/test.properties"
mkdir -p "$work/playback"
echo "Running NightlyComposeTest through HTTPS"
./mvnw --batch-mode test -Dsurefire.excludedGroups= -Dgroups=NightlyComposeTest \
  -Djacoco.skip=true -Dcheckstyle.skip=true -Dspotless.check.skip=true \
  -DfailIfNoTests=true -Dsurefire.systemPropertiesFile="$work/test.properties" >"$work/playback/maven.log" 2>&1
evidence passed
