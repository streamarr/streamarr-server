#!/bin/bash
# Switches Docker to its classic image store, keeping the runner's other daemon settings, and
# restarts it. Pack's export saves the run image back out of Docker, and Docker before 29.9.0 can
# save it incomplete from the containerd image store when it shares layers with the builder: Pack
# then fails with "failed to fetch base layers" (buildpacks/pack#2747). ubuntu-26.04 runners ship
# Docker 29.4.2 with that store on. Remove this once they ship Docker 29.9.0 or later
# (actions/runner-images#15330).

set -euo pipefail

config="${1:?Usage: use-classic-image-store.sh <daemon.json>}"

settings='{}'
if sudo test -s "${config}"; then
  settings="$(sudo cat "${config}")"
fi
sudo mkdir -p "$(dirname "${config}")"
jq '.features["containerd-snapshotter"] = false' <<<"${settings}" | sudo tee "${config}" >/dev/null
sudo systemctl restart docker

driver_status="$(docker info --format '{{json .DriverStatus}}')"
if [[ ${driver_status} == *io.containerd.snapshotter* ]]; then
  echo "Docker still stores images in containerd after switching to its classic image store" >&2
  exit 1
fi
docker info --format 'Docker {{.ServerVersion}} stores images with {{.Driver}}'
