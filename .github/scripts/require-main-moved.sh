#!/usr/bin/env bash
set -euo pipefail

pushed=$(git rev-parse HEAD)
main=$(git ls-remote origin refs/heads/main | awk '$2 == "refs/heads/main" { print $1 }')
if [[ -z "${main}" ]]; then
  echo '::error title=Contracts push failed::origin has no branch named main.'
  exit 1
fi

if [[ "${main}" == "${pushed}" ]]; then
  echo "::error title=Contracts push failed::The push failed and main still points at ${pushed}."
  exit 1
fi

echo "::notice title=Contracts module not published::main now points at ${main}, not ${pushed}. The run for ${main} publishes the contracts."
