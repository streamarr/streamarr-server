"""Emit Compose settings after checking the release record and its image."""

import argparse
import json
import os
import re
import subprocess
import sys


def unique_fields(pairs):
    fields = dict(pairs)
    if len(fields) != len(pairs):
        sys.exit("Duplicate field in the web image record")
    return fields


def matches(value, pattern):
    return isinstance(value, str) and re.fullmatch(pattern, value)


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--nightly", action="store_true", help="also accept a test-only source revision")
options = parser.parse_args()
try:
    record = json.load(sys.stdin, object_pairs_hook=unique_fields)
except json.JSONDecodeError:
    sys.exit("Invalid JSON in the web image record")

revision_pattern = r"[0-9a-f]{40}"
digest_pattern = r"sha256:[0-9a-f]{64}"
if not isinstance(record, dict):
    sys.exit("Expected a web image record")
if options.nightly and set(record) == {"testWebRevision"} and matches(record["testWebRevision"], revision_pattern):
    print(f"STREAMARR_WEB_REVISION={record['testWebRevision']}")
    print("STREAMARR_BUILD_TEST_WEB=true")
    sys.exit(0)

if set(record) != {"webImage", "webRevision", "serverRevision", "serverManifest"}:
    sys.exit("A complete images.json release record is required. Test fixtures cannot be deployed.")
image = record["webImage"]
revision = record["webRevision"]
if not matches(image, r"streamarr/streamarr-web@" + digest_pattern):
    sys.exit("Expected the streamarr/streamarr-web Docker Hub digest in the release record")
if not matches(revision, revision_pattern) or not matches(record["serverRevision"], revision_pattern):
    sys.exit("Expected full source revisions in the release record")
if not matches(record["serverManifest"], digest_pattern):
    sys.exit("Expected a serverManifest digest in the release record")

try:
    index = json.loads(subprocess.check_output(["docker", "buildx", "imagetools", "inspect", "--raw", image]))
    platforms = [item.get("platform", {}) for item in index.get("manifests", [])]
    architectures = {p.get("architecture") for p in platforms if p.get("os") == "linux"}
    if not {"amd64", "arm64"}.issubset(architectures):
        sys.exit("Expected a Linux amd64 and arm64 web image index")

    # Without --platform, inspect can return a cached native image after a cross-platform pull.
    requested = os.environ.get("DOCKER_DEFAULT_PLATFORM")
    platform = ["--platform", requested] if requested else []
    subprocess.run(["docker", "pull", *platform, image], check=True, stdout=sys.stderr)
    label = subprocess.check_output(
        ["docker", "image", "inspect", *platform, "--format", '{{index .Config.Labels "org.opencontainers.image.revision"}}', image],
        text=True,
    )
except (subprocess.CalledProcessError, json.JSONDecodeError):
    sys.exit("Could not inspect or pull the selected Docker Hub index")
if label.strip() != revision:
    sys.exit("The image revision does not match webRevision in images.json")

print(f"STREAMARR_WEB_IMAGE={image}")
print(f"STREAMARR_WEB_REVISION={revision}")
