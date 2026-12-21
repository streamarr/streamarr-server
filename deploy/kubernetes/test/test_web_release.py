"""Check the production Helm values and the nightly environment at the release command."""

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

KUBERNETES = Path(__file__).resolve().parents[1]
SELECTOR = KUBERNETES / "web-release.py"
REVISION = "b" * 40
FIXTURE = {"testWebRevision": REVISION}
RELEASE = {
    "webImage": "ghcr.io/streamarr/streamarr-web@sha256:" + "a" * 64,
    "webRevision": REVISION,
    "serverRevision": "c" * 40,
    "serverManifest": "sha256:" + "d" * 64,
}


class WebReleaseTests(unittest.TestCase):
    def select(self, record, *, nightly=False):
        with tempfile.TemporaryDirectory() as folder:
            if record is not None:
                (Path(folder) / "web-image.json").write_text(record)
            args = ["--nightly"] if nightly else []
            return subprocess.run([sys.executable, str(SELECTOR), *args], cwd=folder, capture_output=True,
                                  text=True, timeout=10, check=False)

    def test_checked_in_record_selects_a_nightly_image(self):
        result = subprocess.run([sys.executable, str(SELECTOR), "--nightly"], cwd=KUBERNETES.parents[1],
                                capture_output=True, text=True, timeout=10, check=False)

        self.assertEqual(result.returncode, 0, result.stderr)
        revision, image = result.stdout.splitlines()
        self.assertRegex(revision, r"^STREAMARR_WEB_REVISION=[0-9a-f]{40}$")
        self.assertRegex(image, r"^STREAMARR_(TEST_)?WEB_IMAGE=.+")

    def test_only_the_nightly_suite_can_build_from_a_fixture(self):
        record = json.dumps(FIXTURE)
        nightly = self.select(record, nightly=True)
        production = self.select(record)

        self.assertEqual(nightly.returncode, 0, nightly.stderr)
        self.assertEqual(nightly.stdout.splitlines(), [
            f"STREAMARR_WEB_REVISION={REVISION}",
            f"STREAMARR_TEST_WEB_IMAGE=streamarr-web:nightly-{REVISION}",
        ])
        self.assertNotEqual(production.returncode, 0)
        self.assertEqual(production.stdout, "")
        self.assertIn("images.json", production.stderr)

    def test_install_and_nightly_use_the_same_published_digest_and_revision(self):
        record = json.dumps(RELEASE)
        production = self.select(record)
        nightly = self.select(record, nightly=True)

        self.assertEqual(production.returncode, 0, production.stderr)
        self.assertEqual(json.loads(production.stdout), {
            "web": {"image": RELEASE["webImage"], "revision": REVISION},
        })
        self.assertEqual(nightly.returncode, 0, nightly.stderr)
        self.assertEqual(nightly.stdout.splitlines(), [
            f"STREAMARR_WEB_REVISION={REVISION}",
            f"STREAMARR_WEB_IMAGE={RELEASE['webImage']}",
        ])

    def assert_rejected(self, record):
        for nightly in (False, True):
            with self.subTest(nightly=nightly, record=record):
                result = self.select(record, nightly=nightly)

                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")
                self.assertIn("web-image.json", result.stderr)

    def test_missing_malformed_and_ambiguous_records_never_select_a_build(self):
        duplicate = '{"testWebRevision":"main","testWebRevision":"' + REVISION + '"}'
        for record in (None, "", "{", "null", "[]", "{}", duplicate, json.dumps(FIXTURE | RELEASE),
                       json.dumps(FIXTURE | {"extra": ""}), json.dumps(RELEASE | {"extra": ""})):
            self.assert_rejected(record)
        for key in RELEASE:
            self.assert_rejected(json.dumps({k: v for k, v in RELEASE.items() if k != key}))

    def test_unpinned_or_invalid_values_never_reach_helm_or_the_nightly_environment(self):
        for revision in (None, 42, "main", "f" * 39, "z" * 40, REVISION + "\n"):
            self.assert_rejected(json.dumps({"testWebRevision": revision}))
        for key, value in (
            ("webImage", "ghcr.io/streamarr/streamarr-web:latest"),
            ("webImage", RELEASE["webImage"].replace("ghcr.io", "elsewhere.example")),
            ("webImage", RELEASE["webImage"][:-1]), ("webImage", "sha256:" + "a" * 64),
            ("webRevision", "main"), ("webRevision", REVISION + "\nOTHER=bad"),
            ("serverRevision", "c" * 39), ("serverRevision", None),
            ("serverManifest", "sha256:" + "g" * 64), ("serverManifest", "d" * 64),
        ):
            self.assert_rejected(json.dumps(RELEASE | {key: value}))
