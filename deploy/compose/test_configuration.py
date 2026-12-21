"""Public Compose configuration with no operator shell settings or .env."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


def config(*files, release=None):
    output = subprocess.check_output(
        ["docker", "compose", "-f", "docker-compose.yml", "--env-file", ".env.example",
         *(["--env-file", release] if release else []),
         *[item for path in files for item in ("-f", path)], "config", "--format", "json"],
        env={"PATH": os.environ["PATH"], "HOME": os.environ["HOME"]}, timeout=15,
    )
    return json.loads(output)["services"]


class ComposeConfigurationTests(unittest.TestCase):
    def test_database_only_development_needs_no_worker_or_web_release(self):
        services = config()
        self.assertEqual(services["postgres"]["ports"][0]["published"], "5432")
        self.assertFalse(services["postgres"].get("depends_on"))

    def test_cold_start_waits_for_database_readiness_before_starting_the_server(self):
        services = config()
        postgres = services["streamarr-server"]["depends_on"]["postgres"]
        self.assertEqual(postgres["condition"], "service_healthy")
        self.assertIn("healthcheck", services["postgres"])

    def test_default_stack_publishes_https_and_keeps_the_server_private(self):
        services = config()
        self.assertFalse(services["streamarr-server"].get("ports"))
        self.assertEqual([(port["published"], port["target"]) for port in services["web"]["ports"]],
                         [("443", 8443)])

    def test_web_runs_without_write_access_to_the_release_or_certificate(self):
        web = config()["web"]
        self.assertTrue(web.get("read_only"))
        self.assertEqual(web["cap_drop"], ["ALL"])
        self.assertIn("no-new-privileges:true", web["security_opt"])
        mounts = {volume["target"]: volume for volume in web["volumes"]}
        self.assertEqual(set(mounts), {"/tls/tls.crt", "/tls/tls.key"})
        for mount in mounts.values():
            self.assertTrue(mount.get("read_only"))
            self.assertFalse(mount["bind"].get("create_host_path"))

    def test_existing_proxy_uses_only_private_http_without_local_certificates(self):
        services = config("deploy/compose/proxy.yml")
        self.assertFalse(services["streamarr-server"].get("ports"))
        web = services["web"]
        self.assertFalse(web.get("ports"))
        self.assertEqual(web["environment"]["WEB_MODE"], "http")
        self.assertFalse(any(volume["target"].startswith("/tls/") for volume in web.get("volumes", [])))

    def test_invalid_release_records_cannot_select_a_web_image(self):
        repository = "ghcr.io/streamarr/streamarr-web"
        digest = hashlib.sha256(b"invalid record fixture").hexdigest()
        for record, invalid in [
            ({}, "webImage"),
            ({"webImage": "example.org/web@sha256:" + digest, "webRevision": "a" * 40}, "webImage"),
            ({"webImage": repository + ":latest", "webRevision": "a" * 40}, "webImage"),
            ({"webImage": repository + "@sha256:abcd", "webRevision": "a" * 40}, "webImage"),
            ({"webImage": repository + "@sha256:" + digest, "webRevision": "main"}, "webRevision"),
        ]:
            with self.subTest(record=record):
                result = subprocess.run(
                    [sys.executable, "deploy/compose/web-release.py"], input=json.dumps(record),
                    env={"PATH": ""}, capture_output=True, text=True, timeout=5,
                )
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(invalid, result.stderr)
                self.assertEqual(result.stdout, "")

    def test_release_settings_require_the_revision_on_the_pulled_image(self):
        digest = hashlib.sha256(b"disposable release fixture").hexdigest()
        image = "ghcr.io/streamarr/streamarr-web@sha256:" + digest
        revision = "a" * 40
        with tempfile.TemporaryDirectory() as directory:
            docker = Path(directory) / "docker"
            docker.write_text("""#!/bin/sh
case "$1" in
  pull) echo "pulled" ;;
  image) echo "$IMAGE_LABEL" ;;
  *) exit 1 ;;
esac
""")
            docker.chmod(0o700)
            for label in [revision, "b" * 40, ""]:
                with self.subTest(label=label):
                    result = subprocess.run(
                        [sys.executable, "deploy/compose/web-release.py"],
                        input=json.dumps({"webImage": image, "webRevision": revision}),
                        env={"PATH": directory, "IMAGE_LABEL": label}, capture_output=True, text=True, timeout=5,
                    )
                    if label == revision:
                        self.assertEqual(result.returncode, 0, result.stderr)
                        release = Path(directory) / "web.env"
                        release.write_text(result.stdout)
                        web = config(release=release)["web"]
                        self.assertEqual(web["image"], image)
                        self.assertEqual(web["environment"]["STREAMARR_WEB_REVISION"], revision)
                    else:
                        self.assertNotEqual(result.returncode, 0)
                        self.assertIn("webRevision", result.stderr)
                        self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
