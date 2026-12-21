"""Read the selected web release's images.json and emit Compose environment settings."""

import json
import re
import subprocess
import sys

record = json.load(sys.stdin)
image = record.get("webImage")
revision = record.get("webRevision")
if not isinstance(image, str) or not re.fullmatch(r"ghcr\.io/streamarr/streamarr-web@sha256:[a-f0-9]{64}", image):
    sys.exit("Expected webImage pinned by digest in images.json")
if not isinstance(revision, str) or not re.fullmatch(r"[a-f0-9]{40}", revision):
    sys.exit("Expected the full webRevision in images.json")

subprocess.run(["docker", "pull", image], check=True, stdout=sys.stderr)
label = subprocess.check_output(
    ["docker", "image", "inspect", "--format", '{{index .Config.Labels "org.opencontainers.image.revision"}}', image],
    text=True,
)
if label.strip() != revision:
    sys.exit("The image revision does not match webRevision in images.json")

print(f"STREAMARR_WEB_IMAGE={image}")
print(f"STREAMARR_WEB_REVISION={revision}")
