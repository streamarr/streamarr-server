"""Pull the pinned web index into kind without exporting a partially cached Docker image."""

import hashlib
import json
import os
import re
import subprocess
import sys


def native_manifest(index, arch):
    digests = {}
    for descriptor in index["manifests"]:
        platform = descriptor.get("platform", {})
        cpu = platform.get("architecture")
        if platform.get("os") != "linux" or cpu not in ("amd64", "arm64"):
            continue
        digest = descriptor["digest"]
        if cpu in digests or digest in digests.values() or not re.fullmatch("sha256:[0-9a-f]{64}", digest):
            sys.exit(f"Expected a distinct manifest digest for linux/{cpu}")
        digests[cpu] = digest

    if set(digests) != {"amd64", "arm64"}:
        sys.exit("The web index must include Linux amd64 and arm64")
    return digests[arch]


def main():
    node = sys.argv[1]
    image = os.environ["STREAMARR_WEB_IMAGE"]
    revision = os.environ["STREAMARR_WEB_REVISION"]
    if not re.fullmatch("streamarr/streamarr-web@sha256:[0-9a-f]{64}", image) or not re.fullmatch("[0-9a-f]{40}", revision):
        sys.exit("Expected the Docker Hub index and full source revision from images.json")

    def run(*command):
        return subprocess.check_output(["docker", "exec", node, *command], timeout=180)

    def content(digest):
        data = run("ctr", "-n", "k8s.io", "content", "get", digest)
        if "sha256:" + hashlib.sha256(data).hexdigest() != digest:
            sys.exit("The imported web content does not match its digest")
        return json.loads(data)

    arch = {"x86_64": "amd64", "aarch64": "arm64"}[run("uname", "-m").decode().strip()]
    reference = "docker.io/" + image
    run("crictl", "pull", reference)
    imported = json.loads(run("crictl", "inspecti", reference))
    index = content(image.split("@")[1])
    manifest = content(native_manifest(index, arch))
    if manifest["config"]["digest"] != imported["status"]["id"]:
        sys.exit("The running image configuration does not match the native manifest")

    spec = imported["info"]["imageSpec"]
    if spec["os"] != "linux" or spec["architecture"] != arch:
        sys.exit(f"Expected linux/{arch} on the kind node")
    if spec["config"]["Labels"].get("org.opencontainers.image.revision") != revision:
        sys.exit("The imported image does not match STREAMARR_WEB_REVISION")
    print(image)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, TypeError, ValueError, AttributeError):
        sys.exit("Expected a web image index and complete metadata for a supported Linux platform")
