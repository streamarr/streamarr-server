"""Public Compose configuration with no operator shell settings or .env."""

import hashlib
from itertools import product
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


def release_record():
    digest = hashlib.sha256(b"disposable release fixture").hexdigest()
    return {"webImage": "ghcr.io/streamarr/streamarr-web@sha256:" + digest, "webRevision": "a" * 40,
            "serverRevision": "c" * 40, "serverManifest": "sha256:" + digest}


def select(raw, *, nightly, label="a" * 40):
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
        command = [sys.executable, "deploy/compose/web-release.py"]
        if nightly:
            command.append("--nightly")
        return subprocess.run(command, input=raw, capture_output=True, text=True, timeout=5,
                              env={"PATH": directory, "IMAGE_LABEL": label})


class ComposeConfigurationTests(unittest.TestCase):
    def test_database_only_development_needs_no_worker_or_web_release(self):
        services = config()
        self.assertEqual(services["postgres"]["ports"][0]["published"], "5432")
        self.assertFalse(services["postgres"].get("depends_on"))

    def test_cold_start_waits_for_database_readiness_before_starting_the_server(self):
        services = config()
        postgres = services["streamarr-server"]["depends_on"]["postgres"]
        self.assertEqual(postgres["condition"], "service_healthy")
        self.assertTrue(services["postgres"]["healthcheck"].get("start_period"), "allow slow first initialization")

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

    def test_proxy_reaches_only_web_on_its_own_network(self):
        with tempfile.TemporaryDirectory() as directory:
            env = Path(directory) / "fixture.env"
            env.write_text(f"STREAMARR_TLS_DIR={directory}\nSTREAMARR_WEB_IMAGE=fixture:test\nSTREAMARR_HTTPS_PORT=9443\n")
            services = config("deploy/compose/proxy.yml", "deploy/compose/test-proxy.yml", release=env)
        networks = set(services["proxy"]["networks"])
        self.assertTrue(networks)
        others = {name for name, service in services.items()
                  if name != "proxy" and networks.intersection(service.get("networks", {}))}
        self.assertEqual(others, {"web"})
        self.assertTrue(set(services["web"]["networks"]).intersection(services["streamarr-server"]["networks"]))

    def test_browser_failure_report_survives_cleanup_without_private_data(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "evidence"
            with tempfile.TemporaryDirectory() as private:
                work = Path(private)
                (work / "access.log").write_text(
                    "POST /api/auth/setup 201\nPOST /api/auth/refresh 200\nPOST /graphql 502\n"
                    "GET /api/stream/private-probe?ps=private-probe&t=private-probe 401\n"
                )
                (work / "playwright.log").write_text(
                    "  1) e2e/public.deployment.ts:50:1 › private-probe\n"
                    "    Error: expect(locator).toBeVisible() failed\n"
                    "    Error: page.evaluate: TypeError: Failed to fetch private-probe\n"
                    "    > 65 | private-probe\nCookie: private-probe\n"
                )
                (work / "error-context.md").write_text("- alert: Couldn't confirm you're signed in.\nprivate-probe")
                (work / "tls.key").write_text("private-probe")
                result = subprocess.run(
                    [sys.executable, "deploy/compose/evidence.py", "proxy", "failed", private, str(output)],
                    input='web-1 | {"level":"error","msg":"private-probe"}\n'
                          'streamarr-server-1 | ERROR password=private-probe\n',
                    text=True, capture_output=True, timeout=5,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
            report = (output / "proxy.txt").read_text()
            for expected in ["proxy failed", "POST /api/auth/refresh 200", "POST /graphql 502", "web error 1",
                             "streamarr-server error 1", "public.deployment.ts:50", "line 65", "session check", "fetch failed"]:
                self.assertIn(expected, report)
            self.assertNotIn("private-probe", report + result.stdout + result.stderr)
            self.assertEqual(list(output.iterdir()), [output / "proxy.txt"])

    def test_playback_failure_before_surefire_is_distinct_from_a_failed_test(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "evidence"
            (Path(directory) / "maven.log").write_text(
                "[FATAL] Non-resolvable parent POM private-probe: PKIX path building failed\n"
            )
            subprocess.run([sys.executable, "deploy/compose/evidence.py", "playback", "failed", directory, str(output)],
                           check=True, timeout=5)
            self.assertEqual((output / "playback.txt").read_text().splitlines(),
                             ["playback failed", "No Surefire report. Check Maven and test startup.",
                              "Maven parent resolution failed", "Certificate validation failed"])

    def test_playback_report_identifies_failing_cases_without_disclosing_raw_diagnostics(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "evidence"
            with tempfile.TemporaryDirectory() as private:
                work = Path(private)
                (work / "compose.log").write_text(
                    'web-1 | {"level":"error","msg":"https://example.org/?t=private-probe"}\n'
                    'streamarr-server-1 | ERROR password=private-probe\n'
                    'transcode-worker-1 | WARN private-probe\n'
                )
                (work / "TEST-com.streamarr.server.compose.NightlyComposeTest.xml").write_text("""
                    <testsuite>
                      <testcase name="shouldReturnTheRequestedSourceBytesWhenADirectPlayClientSeeks">
                        <failure message="private-probe">Authorization: private-probe</failure>
                      </testcase>
                      <testcase name="private-probe"><error type="private-probe"/></testcase>
                      <testcase name="initializationError"><failure>private-probe</failure></testcase>
                      <testcase name="shouldAddTheMovieWithoutAScanWhenAFileAppearsInTheWatchedLibraryFolder"/>
                      <system-out>Cookie: private-probe</system-out>
                    </testsuite>
                """)
                result = subprocess.run(
                    [sys.executable, "deploy/compose/evidence.py", "playback", "failed", private, str(output)],
                    capture_output=True, text=True, check=True, timeout=5,
                )
            report = (output / "playback.txt").read_text()
            for expected in ["playback failed", "web error 1", "streamarr-server error 1", "transcode-worker warn 1",
                             "direct play failure", "other error", "library watcher passed",
                             "deployment startup failure", "Surefire tests 4, failures 2, errors 1, skipped 0"]:
                self.assertIn(expected, report)
            self.assertNotIn("private-probe", report + result.stdout + result.stderr)
            self.assertEqual(list(output.iterdir()), [output / "playback.txt"])

    def test_playback_keeps_service_counts_when_the_test_report_is_incomplete(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            (work / "compose.log").write_text("streamarr-server-1 | ERROR private-probe\n")
            (work / "TEST-com.streamarr.server.compose.NightlyComposeTest.xml").write_text("<testsuite>private-probe")
            output = work / "evidence"
            subprocess.run([sys.executable, "deploy/compose/evidence.py", "playback", "failed", directory, str(output)],
                           check=True, timeout=5)
            self.assertEqual((output / "playback.txt").read_text().splitlines(),
                             ["playback failed", "Incomplete Surefire report", "streamarr-server error 1"])

    def test_worker_uses_the_checked_in_digest_and_never_defaults_to_a_floating_image(self):
        worker = config(release="worker-image.env")["transcode-worker"]["image"]
        self.assertEqual("STREAMARR_WORKER_IMAGE=" + worker, Path("worker-image.env").read_text().strip())
        self.assertRegex(worker, r"@sha256:[0-9a-f]{64}$")
        self.assertEqual(config()["transcode-worker"]["image"], "scratch")

    def test_nightly_accepts_the_explicit_fixture_and_production_refuses_it(self):
        revision = "7e80a2382d8a3b41e3fe5f346f056782deff75e2"
        fixture = json.dumps({"testWebRevision": revision})
        nightly = select(fixture, nightly=True)
        self.assertEqual(nightly.returncode, 0, nightly.stderr)
        self.assertEqual(nightly.stdout.splitlines(),
                         [f"STREAMARR_WEB_REVISION={revision}", "STREAMARR_BUILD_TEST_WEB=true"])
        production = select(fixture, nightly=False)
        self.assertNotEqual(production.returncode, 0)
        self.assertEqual(production.stdout, "")

    def test_both_commands_refuse_malformed_mixed_and_partial_records(self):
        record = release_record()
        fixture = {"testWebRevision": "a" * 40}
        duplicate = '{"testWebRevision":"' + "a" * 40 + '","testWebRevision":"' + "b" * 40 + '"}'
        invalid = ["", "null", "{", "{}", "[]", duplicate, json.dumps({"testWebRevision": "main"}),
                   json.dumps(fixture | {"extra": True}), json.dumps(fixture | record)]
        for key in record:
            invalid.append(json.dumps({k: value for k, value in record.items() if k != key}))
            invalid.append(json.dumps(record | {key: "invalid"}))
        for image in ["example.org/web@sha256:" + "a" * 64, "ghcr.io/streamarr/streamarr-web:latest"]:
            invalid.append(json.dumps(record | {"webImage": image}))
        for raw, nightly in product(invalid, (False, True)):
            with self.subTest(record=raw, nightly=nightly):
                result = select(raw, nightly=nightly)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("record", result.stderr)
                self.assertEqual(result.stdout, "")

    def test_release_settings_require_the_revision_on_the_pulled_image(self):
        record = release_record()
        for label, nightly in product((record["webRevision"], "b" * 40, ""), (False, True)):
            with self.subTest(label=label, nightly=nightly):
                result = select(json.dumps(record), nightly=nightly, label=label)
                if label != record["webRevision"]:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("webRevision", result.stderr)
                    self.assertEqual(result.stdout, "")
                    continue
                self.assertEqual(result.returncode, 0, result.stderr)
                with tempfile.TemporaryDirectory() as directory:
                    release = Path(directory) / "web.env"
                    release.write_text(result.stdout)
                    web = config(release=release)["web"]
                self.assertEqual(web["image"], record["webImage"])
                self.assertEqual(web["environment"]["STREAMARR_WEB_REVISION"], record["webRevision"])
                self.assertNotIn("STREAMARR_BUILD_TEST_WEB", result.stdout)


if __name__ == "__main__":
    unittest.main()
