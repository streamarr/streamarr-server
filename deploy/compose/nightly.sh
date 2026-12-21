#!/usr/bin/env bash
set -euo pipefail

: "${WEB_SOURCE:?Set WEB_SOURCE to the absolute path of the built web revision}"
: "${STREAMARR_SERVER_IMAGE:?Build the server under test first}"
: "${STREAMARR_WEB_IMAGE:?Set STREAMARR_WEB_IMAGE from images.json}"
: "${STREAMARR_WEB_REVISION:?Set STREAMARR_WEB_REVISION from images.json}"

label=$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$STREAMARR_WEB_IMAGE")
[[ $label == "$STREAMARR_WEB_REVISION" ]] || { echo 'Wrong web image revision' >&2; exit 1; }

work=$(mktemp -d)
export STREAMARR_TLS_DIR=$work STREAMARR_MEDIA_PATH=$work/media STREAMARR_DATA_PATH=
export NODE_EXTRA_CA_CERTS=$work/ca.crt
mkdir -p "$STREAMARR_MEDIA_PATH/test"
bash deploy/compose/test-tls.sh "$work"
port=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
export STREAMARR_HTTPS_PORT=127.0.0.1:$port STREAMARR_BASE_URL=https://localhost:$port

project=nightly-${work##*.}
project=${project,,}
fixture="streamarr-compose-test:$project"
files=(-f docker-compose.yml -f deploy/compose/browser.yml)
compose() {
  docker compose -p "$project" --env-file worker-image.env --env-file .env.example "${files[@]}" "$@"
}
cleanup() {
  compose down --volumes
  if docker image inspect "$fixture" >/dev/null 2>&1; then
    docker image rm "$fixture"
  fi
  rm -rf "$work"
}
trap cleanup EXIT

ready() {
  curl --silent --show-error --fail --retry 60 --retry-delay 1 --retry-all-errors \
    --retry-max-time 120 --max-time 5 --cacert "$NODE_EXTRA_CA_CERTS" "$STREAMARR_BASE_URL/api/auth/status" -o /dev/null
}

browser() {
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
    bash e2e/image/deployment.sh)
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
for origin in '' http://localhost https://localhost/app https://localhost:65536; do
  STREAMARR_BASE_URL=$origin reject 'STREAMARR_BASE_URL'
done
STREAMARR_TLS_DIR="$work/missing" reject 'tls.'
STREAMARR_WEB_IMAGE= reject 'scratch'
STREAMARR_WEB_REVISION= reject 'STREAMARR_WEB_REVISION'
STREAMARR_WEB_REVISION=invalid reject 'STREAMARR_WEB_REVISION'

browser web

# A distinguishable second release built only for this project, never pushed.
alternate=$work/alternate
mkdir "$alternate"
cp -R "$WEB_SOURCE"/{dist,Dockerfile,deploy} "$alternate"
printf '\n<!-- upgrade fixture -->\n' >> "$alternate/dist/index.html"
for script in sw.js renewal-worker.js; do
  printf '\n// upgrade fixture\n' >> "$alternate/dist/$script"
done
sed -i '/Content-Security-Policy:/s/$/; report-to upgrade/' "$alternate/dist/_headers"
docker build -q -t "$fixture" "$alternate"
STREAMARR_WEB_IMAGE=$fixture reject 'Pin STREAMARR_WEB_IMAGE'
printf 'services:\n  web:\n    image: %s\n' "$fixture" > "$work/fixture.yml"
compose -f "$work/fixture.yml" up -d --no-deps web
ready
WEB_SOURCE=$alternate python3 deploy/compose/test_web.py -v
compose up -d --no-deps web
ready
python3 deploy/compose/test_web.py -v
compose down --volumes

files+=(-f deploy/compose/proxy.yml -f deploy/compose/test-proxy.yml)
browser proxy
compose down --volumes

keytool -importcert -noprompt -alias nightly -file "$NODE_EXTRA_CA_CERTS" \
  -keystore "$work/trust" -storepass changeit
./mvnw --batch-mode test -Dsurefire.excludedGroups= -Dgroups=NightlyComposeTest \
  -Djacoco.skip=true -Dcheckstyle.skip=true -Dspotless.check.skip=true \
  -Djavax.net.ssl.trustStore="$work/trust" -Djavax.net.ssl.trustStorePassword=changeit
