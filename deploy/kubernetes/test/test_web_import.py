"""Exercise the kind image import command against a disposable container runtime."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

IMPORT = Path(__file__).with_name("import-web-image.py")
REVISION = "b" * 40
REPOSITORY = "streamarr/streamarr-web@"

# The fake node exposes its local image only after a successful pull by index digest.
DOCKER = """#!/usr/bin/env python3
import os, shutil, sys
from pathlib import Path
_, operation, node, *command = sys.argv
if operation != "exec" or node != "test-node":
    sys.exit(2)
ref = "docker.io/" + os.environ["STREAMARR_WEB_IMAGE"]
if command == ["uname", "-m"]:
    print(Path("machine").read_text())
elif command == ["crictl", "pull", ref]:
    shutil.copyfile("registry", "imported")
elif command == ["crictl", "inspecti", ref]:
    print(Path("imported").read_text())
elif command[:-1] == ["ctr", "-n", "k8s.io", "content", "get"]:
    sys.stdout.buffer.write(Path(command[-1]).read_bytes())
else:
    sys.exit(2)
"""


class WebImportTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        docker = self.root / "docker"
        docker.write_text(DOCKER)
        docker.chmod(0o700)
        self.manifests = []
        self.images = {}
        for arch in ("arm64", "unknown", "amd64"):
            spec = {"os": "linux", "architecture": arch,
                    "config": {"Labels": {"org.opencontainers.image.revision": REVISION}}}
            config = self.blob(spec)
            manifest = self.blob({"schemaVersion": 2, "config": {"digest": config}})
            self.manifests.append({"platform": {"os": "linux", "architecture": arch}, "digest": manifest})
            self.images[arch] = {"status": {"id": config}, "info": {"imageSpec": spec}}

    def blob(self, value):
        data = json.dumps(value).encode()
        digest = "sha256:" + hashlib.sha256(data).hexdigest()
        (self.root / digest).write_bytes(data)
        return digest

    def pull(self, *, arch="amd64", reference=None, revision=REVISION):
        index = self.blob({"schemaVersion": 2, "manifests": self.manifests})
        self.reference = reference or REPOSITORY + index
        (self.root / "registry").write_text(json.dumps(self.images[arch]))
        (self.root / "machine").write_text({"amd64": "x86_64", "arm64": "aarch64"}[arch])
        environment = os.environ | {"PATH": f"{self.root}:{os.environ['PATH']}",
                                    "STREAMARR_WEB_IMAGE": self.reference, "STREAMARR_WEB_REVISION": revision}
        return subprocess.run([sys.executable, str(IMPORT), "test-node"], cwd=self.root, env=environment,
                              capture_output=True, text=True, timeout=10, check=False)

    def test_kind_imports_the_native_image_and_retains_the_index_pin(self):
        for arch in ("amd64", "arm64"):
            with self.subTest(arch=arch):
                result = self.pull(arch=arch)

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), self.reference)
                self.assertEqual(json.loads((self.root / "imported").read_text()), self.images[arch])

    def test_invalid_release_inputs_never_enter_the_node(self):
        for reference in ("ghcr.io/" + REPOSITORY + "sha256:" + "a" * 64, "streamarr/streamarr-web:latest",
                          "streamarr/streamarr-web:1.2.3", REPOSITORY + "sha256:" + "A" * 64):
            with self.subTest(reference=reference):
                result = self.pull(reference=reference)

                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")
                self.assertFalse((self.root / "imported").exists())
        self.assertNotEqual(self.pull(revision="main").returncode, 0)
        self.assertFalse((self.root / "imported").exists())

    def assert_no_pin(self, result):
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")

    def test_a_wrong_platform_or_revision_cannot_supply_the_chart_image(self):
        self.assert_no_pin(self.pull(revision="a" * 40))
        self.images["arm64"]["info"]["imageSpec"]["architecture"] = "amd64"
        self.assert_no_pin(self.pull(arch="arm64"))
        self.images["amd64"]["info"]["imageSpec"]["os"] = "windows"
        self.assert_no_pin(self.pull())

    def test_only_an_unambiguous_multi_architecture_index_can_supply_the_native_image(self):
        arm64, attestation, amd64 = self.manifests
        for descriptors in ([amd64], [arm64], [amd64, arm64, amd64],
                            [amd64, arm64, arm64], [amd64, attestation],
                            [amd64, arm64 | {"digest": amd64["digest"]}],
                            [amd64, arm64 | {"platform": {"os": "windows", "architecture": "arm64"}}],
                            [amd64, arm64 | {"digest": "invalid"}]):
            with self.subTest(descriptors=descriptors):
                self.manifests = descriptors
                self.assert_no_pin(self.pull())

    def test_single_manifests_and_incomplete_image_metadata_report_a_release_error(self):
        direct = self.pull(reference=REPOSITORY + self.manifests[-1]["digest"])
        del self.images["amd64"]["info"]["imageSpec"]["config"]["Labels"]
        for result in (direct, self.pull()):
            with self.subTest(error=result.stderr):
                self.assert_no_pin(result)
                self.assertIn("web image", result.stderr)
                self.assertNotIn("Traceback", result.stderr)

    def test_a_different_image_with_the_right_platform_and_label_is_rejected(self):
        self.images["amd64"]["status"]["id"] = "sha256:" + "0" * 64
        self.assert_no_pin(self.pull())

    def test_wrong_index_or_child_bytes_are_rejected(self):
        swapped = self.blob({"schemaVersion": 2, "manifests": []})
        (self.root / swapped).write_text(json.dumps({"schemaVersion": 2, "manifests": self.manifests}))
        self.assert_no_pin(self.pull(reference=REPOSITORY + swapped))
        child = self.root / self.manifests[-1]["digest"]
        child.write_text(child.read_text() + " ")
        self.assert_no_pin(self.pull())
