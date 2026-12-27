#!/bin/bash
# Proves the image's JVM runs with the given direct memory limit, also beside an operator's other
# JVM options, and that a limit set in JAVA_TOOL_OPTIONS at run time replaces it.

set -euo pipefail

usage='Usage: verify-direct-memory-image.sh <image> <megabytes>'
image="${1:?${usage}}"
expected="${2:?${usage}}"

if ! docker image inspect "${image}" >/dev/null 2>&1; then
  docker pull "${image}" >/dev/null
fi

require_limit() {
  local megabytes="$1" options="$2" flags bytes
  flags="$(docker run --rm --env JAVA_TOOL_OPTIONS="${options}" --entrypoint /cnb/lifecycle/launcher \
    "${image}" java -XX:+PrintFlagsFinal -version 2>/dev/null)"
  bytes="$(sed -nE 's/.* MaxDirectMemorySize += ([0-9]+) .*/\1/p' <<<"${flags}")"
  if [[ "${bytes}" != "$(( megabytes * 1024 * 1024 ))" ]]; then
    echo "Expected ${megabytes} MB of direct memory with JAVA_TOOL_OPTIONS='${options}'," \
      "but the JVM allows ${bytes:-an unknown number of} bytes" >&2
    exit 1
  fi
}

require_limit "${expected}" ''
require_limit "${expected}" '-Dstreamarr.example=true'
require_limit 64 '-XX:MaxDirectMemorySize=64M'
