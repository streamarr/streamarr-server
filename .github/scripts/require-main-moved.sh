#!/usr/bin/env bash
set -euo pipefail

pushed=$(git rev-parse HEAD)
main=$(git ls-remote --exit-code origin refs/heads/main)
main=${main%%[[:space:]]*}
if [[ "${main}" == "${pushed}" ]]; then
  echo "::error title=Contracts push failed::main still points at ${pushed}, so a newer push did not cause this failure."
  exit 1
fi

echo "::notice title=Contracts module not published::main moved from ${pushed} to ${main} before this push. The run for ${main} publishes the contracts."
