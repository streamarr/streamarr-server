"""Public Compose configuration with no operator shell settings or .env."""

import hashlib
from itertools import product
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest


def config(*files, release=None, **settings):
    output = subprocess.check_output(
        ["docker", "compose", "-f", "docker-compose.yml", "--env-file", ".env.example",
         *(["--env-file", release] if release else []),
         *[item for path in files for item in ("-f", path)], "config", "--format", "json"],
        env={"PATH": os.environ["PATH"], "HOME": os.environ["HOME"], **settings}, timeout=15,
    )
    return json.loads(output)["services"]


def release_record():
    digest = hashlib.sha256(b"disposable release fixture").hexdigest()
    return {"webImage": "streamarr/streamarr-web@sha256:" + digest, "webRevision": "a" * 40,
            "serverRevision": "c" * 40, "serverManifest": "sha256:" + digest}


def select(raw, *, nightly, image=None, platforms=("linux/amd64", "linux/arm64"), native="amd64",
           requested="", labels=None, available=True):
    index = {"manifests": [{"platform": {"os": os_name, "architecture": arch}}
                           for os_name, arch in (item.split("/") for item in platforms)]}
    revisions = labels if labels is not None else dict.fromkeys(("amd64", "arm64"), "a" * 40)
    with tempfile.TemporaryDirectory() as directory:
        cache = Path(directory) / "local-image"
        cache.mkdir()
        if requested:
            (cache / native).write_text(revisions[native] + "\n")
        docker = Path(directory) / "docker"
        docker.write_text("""#!/bin/sh
set -eu
for ref do :; done
test "$ref" = "$INDEX_REF"
case "$1" in
  buildx) echo "$INDEX" ;;
  pull)
    test "$AVAILABLE" = yes
    arch=${DOCKER_DEFAULT_PLATFORM:-$NATIVE}
    arch=${arch#linux/}
    if [ "$2" = --platform ]; then arch=${3#linux/}; fi
    case "$arch" in
      amd64) echo "$AMD_LABEL" > "$CACHE/amd64" ;;
      arm64) echo "$ARM_LABEL" > "$CACHE/arm64" ;;
      *) exit 1 ;;
    esac ;;
  image)
    arch=$NATIVE
    if [ "$3" = --platform ]; then arch=${4#linux/}; fi
    read -r label < "$CACHE/$arch"
    echo "$label" ;;
  *) exit 1 ;;
esac
""")
        docker.chmod(0o700)
        command = [sys.executable, "deploy/compose/web-release.py"]
        if nightly:
            command.append("--nightly")
        return subprocess.run(command, input=raw, capture_output=True, text=True, timeout=5, env={
            "PATH": directory, "CACHE": str(cache), "DOCKER_DEFAULT_PLATFORM": requested,
            "INDEX_REF": image or release_record()["webImage"], "INDEX": json.dumps(index),
            "NATIVE": native, "AVAILABLE": "yes" if available else "no",
            "AMD_LABEL": revisions.get("amd64", ""), "ARM_LABEL": revisions.get("arm64", ""),
        })


def guide_command(heading):
    guide = Path("docs/distributed-transcoding.adoc").read_text()
    section = guide.partition("\n" + heading + "\n")[2].split("\n==", 1)[0]
    block = re.search(r"\[source,bash\]\n----\n(.*?)\n----", section, re.S)
    if not block:
        raise AssertionError(f"Missing Bash example in {heading}")
    return block.group(1)


class ComposeGuideTests(unittest.TestCase):
    def check_prepared(self, root, *, save_media=True, mismatch=None, overrides=()):
        for name in ("docker-compose.yml", "worker-image.env"):
            shutil.copy(name, root)
        env_file = Path(".env.example").read_text()
        if save_media:
            env_file += "\nSTREAMARR_MEDIA_PATH=/library\n"
        (root / ".env").write_text(env_file)
        (root / "verified.env").touch()
        env = {"HOME": str(root), "PATH": os.environ["PATH"], "COMPOSE_PROJECT_NAME": "existing-site",
               "candidate": ".", "media_source": "/library", "STREAMARR_MEDIA_PATH": "/library",
               "STREAMARR_DATA_PATH": "/export/data", "STREAMARR_TLS_DIR": "/export/tls",
               "STREAMARR_WORKER_IMAGE": "example.invalid/stale-worker:old"}
        if mismatch:
            (root / "site.yml").write_text(f'services:\n  {mismatch}:\n    volumes: ["/wrong:/media:ro"]\n')
            overrides = (root / "site.yml",)
        env["COMPOSE_FILE"] = ":".join(["docker-compose.yml", *(file.name for file in overrides)])
        return subprocess.run(["bash", "-c", guide_command("==== Check the prepared settings")], cwd=root,
                              env=env, text=True, capture_output=True, timeout=15)

    def test_exported_paths_cannot_hide_missing_settings_in_the_prepared_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            missing = self.check_prepared(root, save_media=False)
            self.assertNotEqual(missing.returncode, 0)
            self.assertIn("/media", missing.stderr)
            result = self.check_prepared(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertTrue("postgres /var/lib/postgresql existing-site_postgres-data" in result.stdout.splitlines(),
                            "Missing data setting should reveal the named volume")
            self.assertTrue(f"web /tls/tls.key {root}/tls/tls.key" in result.stdout.splitlines(),
                            "Missing TLS setting should reveal the checkout's default key path")

    def test_prepared_copy_rejects_a_different_media_directory_on_any_reader(self):
        for service in ("streamarr-server", "transcode-worker", "library-watcher"):
            with self.subTest(service=service), tempfile.TemporaryDirectory() as directory:
                result = self.check_prepared(Path(directory), mismatch=service)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(service, result.stderr)
                self.assertIn("/media", result.stderr)

    def test_media_lookup_selects_only_the_running_media_bind(self):
        command = """docker() {
  [[ $1 == inspect && ${!#} == running ]] && printf '%s' "$MOUNTS"
}
""" + guide_command("==== Record the running media directory")
        for kind in ("volume", "bind"):
            with self.subTest(kind=kind):
                mounts = [{"Type": "bind", "Destination": "/other", "Source": "/wrong"},
                          {"Type": kind, "Destination": "/media", "Source": "/library path"}]
                result = subprocess.run(["bash", "-c", command], text=True, capture_output=True, timeout=5,
                                        env={"PATH": os.environ["PATH"], "SERVER_CONTAINER": "running",
                                             "MOUNTS": json.dumps(mounts)})
                if kind == "bind":
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(result.stdout.strip(), "Media directory /library path")
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(result.stdout, "")

    def test_gpu_and_loopback_overrides_keep_postgres_private(self):
        guide = Path("docs/distributed-transcoding.adoc").read_text()
        with tempfile.TemporaryDirectory() as directory:
            files = []
            for listing in ("compose-nvidia-gpu", "compose-loopback-postgres"):
                block = guide.partition(f"[source#{listing},yaml]\n----\n")[2].split("\n----")[0]
                self.assertTrue(block, f"Missing guide example {listing}")
                file = Path(directory) / f"{listing}.yml"
                file.write_text(block + "\n")
                files.append(file)
            gpu, loopback = files
            exposed = Path(directory) / "exposed.yml"
            exposed.write_text('services:\n  postgres:\n    ports: !override ["5432:5432"]\n')
            services = config(gpu, exposed, loopback)
            ports = services["postgres"]["ports"]
            self.assertEqual([(p.get("host_ip"), p["published"], p["target"], p["protocol"]) for p in ports],
                             [("127.0.0.1", "5432", 5432, "tcp")])
            devices = services["transcode-worker"]["deploy"]["resources"]["reservations"]["devices"]
            self.assertEqual(devices[0]["driver"], "nvidia")
            self.assertIn("video", devices[0]["capabilities"])

            worker = Path("worker-image.env").read_text().strip().split("=", 1)[1]
            for overrides, host in (((gpu,), "127.0.0.1"), ((gpu, exposed), "all interfaces"),
                                    ((gpu, exposed, loopback), "127.0.0.1")):
                with self.subTest(postgres=host):
                    result = self.check_prepared(Path(directory), overrides=overrides)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertFalse("POSTGRES_PASSWORD" in result.stdout, "Keep the service environment private")
                    lines = result.stdout.splitlines()
                    self.assertEqual([line for line in lines if line.startswith("Port postgres ")],
                                     [f"Port postgres {host} 5432 -> 5432 tcp"])
                    self.assertTrue("Port web all interfaces 443 -> 8443 tcp" in lines, "Check the HTTPS mapping")
                    self.assertTrue(f"Worker {worker}" in lines, "Show the prepared worker pin")
                    self.assertTrue(any(line.startswith("Device nvidia ") and "video" in line for line in lines),
                                    "Show the GPU video reservation")

    def test_combined_upgrade_keeps_the_running_project_and_protected_site_settings(self):
        with tempfile.TemporaryDirectory() as directory:
            live = Path(directory).resolve()
            release = live / "new-checkout"
            release.mkdir()
            for name in ("docker-compose.yml", "worker-image.env"):
                shutil.copy(name, release)
            (live / ".env").write_text(Path(".env.example").read_text()
                                       + f"\nSTREAMARR_MEDIA_PATH={live}/library\nSTREAMARR_TLS_DIR={live}/tls\n")
            (live / "site.yml").write_text('services:\n  web:\n    group_add: ["45678"]\n')
            command = """
set -eu
docker() {
  if [[ $1 == inspect && ${!#} == running ]]; then echo existing-site; else return 1; fi
}
overrides=(site.yml)
""" + guide_command("=== Select a release") + "\n" + guide_command("==== Prepare a combined upgrade") + """
cd "$RELEASE_DIR"
command docker compose --env-file worker-image.env --env-file .env config --format json
"""
            env = {"PATH": os.environ["PATH"], "HOME": directory, "SERVER_CONTAINER": "running",
                   "RELEASE_DIR": str(release)}
            rendered = json.loads(subprocess.check_output(
                ["bash", "-c", command], cwd=live, text=True, timeout=15, env=env))
            self.assertEqual(rendered["volumes"]["postgres-data"]["name"], "existing-site_postgres-data")
            self.assertEqual(rendered["services"]["web"]["group_add"], ["45678"])
            for file in (".env", "site.yml"):
                self.assertEqual((release / file).read_bytes(), (live / file).read_bytes())
                self.assertEqual((release / file).stat().st_mode & 0o777, 0o600)
            for service, target, source in [("web", "/tls/tls.key", "tls/tls.key"),
                                            ("streamarr-server", "/media", "library")]:
                mounts = rendered["services"][service]["volumes"]
                self.assertEqual(next(m["source"] for m in mounts if m["target"] == target), str(live / source))

    def stage_saved_pair(self, root, *, changed=None, available=True):
        record = release_record()
        (root / "target").mkdir()
        (root / "target/web.env").write_text("current settings\n")
        (root / "deploy/compose").mkdir(parents=True)
        shutil.copy("deploy/compose/web-release.py", root / "deploy/compose")
        (root / "web-image.json").write_text(json.dumps(record))
        (root / "worker-image.env").write_bytes(Path("worker-image.env").read_bytes())
        env = {"HOME": str(root), "PATH": f"{root}:{os.environ['PATH']}",
               "SERVER_IMAGE": "streamarr/streamarr-server@sha256:" + "b" * 64,
               "WEB_RELEASE": str(root / "saved.json"), "WEB": record["webImage"],
               "LABEL": record["webRevision"], "AVAILABLE": "yes" if available else "no"}
        for args in (["init", "-q"], ["add", "."],
                     ["-c", "user.name=Fixture", "-c", "user.email=test@example.org", "commit", "-qm", "release"]):
            subprocess.run(["git", *args], cwd=root, env=env, check=True, timeout=5)
        shutil.copy(root / "web-image.json", root / "saved.json")
        if changed:
            (root / changed).write_text("local edit\n")
        (root / "gh").write_text("#!/bin/sh\necho https://example.org/passing-run\n")
        (root / "docker").write_text("""#!/bin/sh
set -eu
for ref do :; done
if [ "$ref" = "$SERVER_IMAGE" ]; then
  case "$*" in
    *Architecture*) echo linux/amd64 ;;
    *revision*) git rev-parse HEAD ;;
  esac
else
  test "$ref" = "$WEB"
  case "$1" in
    buildx) echo '{"manifests":[{"platform":{"os":"linux","architecture":"amd64"}},{"platform":{"os":"linux","architecture":"arm64"}}]}' ;;
    pull) test "$AVAILABLE" = yes && echo "$LABEL" > local-web ;;
    image) cat local-web ;;
  esac
fi
""")
        for tool in ("gh", "docker"):
            (root / tool).chmod(0o700)
        return subprocess.run(["bash", "-c", guide_command("==== Stage a pair")], cwd=root, env=env,
                              text=True, capture_output=True, timeout=10)

    def test_modified_worker_pin_cannot_use_hosted_release_evidence(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result = self.stage_saved_pair(root, changed="worker-image.env")
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertEqual(list(root.glob("target/*/verified.env")), [])
            self.assertEqual((root / "target/web.env").read_text(), "current settings\n")

    def test_rollback_fetches_the_absent_web_image_before_restoring_the_saved_pair(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            record = release_record()
            pins = (f"STREAMARR_WEB_IMAGE={record['webImage']}\nSTREAMARR_WEB_REVISION={record['webRevision']}\n"
                    + "STREAMARR_SERVER_IMAGE=streamarr/streamarr-server@sha256:" + "b" * 64 + "\n")
            result = self.stage_saved_pair(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((root / "local-web").read_text().strip(), record["webRevision"])
            self.assertEqual((root / "target/web.env").read_text(), "current settings\n")
            candidate, = root.glob("target/pair.*")
            command = guide_command("==== Roll back either upgrade")
            env = {"candidate": str(candidate), "BACKUP_DIR": directory, "PATH": f"{root}:{os.environ['PATH']}"}
            (root / "web.env").write_text(pins.replace("b" * 64, "c" * 64))
            wrong = subprocess.run(["bash", "-c", command], cwd=root, env=env, capture_output=True, timeout=5)
            self.assertNotEqual(wrong.returncode, 0)
            self.assertEqual((root / "target/web.env").read_text(), "current settings\n")
            (root / "web.env").write_text(pins)
            subprocess.run(["bash", "-c", command], cwd=root, env=env, check=True, timeout=5)
            self.assertEqual((root / "target/web.env").read_text(), pins)

    def test_rollback_keeps_current_pins_when_the_saved_image_is_unavailable(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result = self.stage_saved_pair(root, available=False)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((root / "local-web").exists())
            self.assertEqual(list(root.glob("target/*/verified.env")), [])
            self.assertEqual((root / "target/web.env").read_text(), "current settings\n")


class ComposeConfigurationTests(unittest.TestCase):
    def test_database_only_development_needs_no_worker_or_web_release(self):
        services = config()
        self.assertEqual([(p.get("host_ip"), p["published"], p["target"]) for p in services["postgres"]["ports"]],
                         [("127.0.0.1", "5432", 5432)])
        self.assertFalse(services["postgres"].get("depends_on"))

    def test_cold_start_waits_for_database_readiness_before_starting_the_server(self):
        services = config()
        postgres = services["streamarr-server"]["depends_on"]["postgres"]
        self.assertEqual(postgres["condition"], "service_healthy")
        self.assertTrue(services["postgres"]["healthcheck"].get("start_period"), "allow slow first initialization")

    def test_server_jvm_options_come_from_the_operator_and_never_reach_the_worker(self):
        services = config(STREAMARR_SERVER_JAVA_TOOL_OPTIONS="-XX:MaxDirectMemorySize=512M")
        self.assertEqual(services["streamarr-server"]["environment"].get("JAVA_TOOL_OPTIONS"),
                         "-XX:MaxDirectMemorySize=512M")
        self.assertNotIn("JAVA_TOOL_OPTIONS", services["transcode-worker"]["environment"])

    def test_default_stack_publishes_https_and_keeps_the_server_private(self):
        services = config()
        self.assertFalse(services["streamarr-server"].get("ports"))
        self.assertEqual(services["web"]["environment"].get("API_UPSTREAM"), "streamarr-server:8080")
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

    def test_checked_in_record_selects_the_nightly_revision(self):
        raw = Path("web-image.json").read_text()
        record = json.loads(raw)
        result = select(raw, nightly=True, image=record.get("webImage"),
                        labels=dict.fromkeys(("amd64", "arm64"), record.get("webRevision", "")))
        self.assertEqual(result.returncode, 0, result.stderr)
        revision = record.get("webRevision") or record["testWebRevision"]
        self.assertIn(f"STREAMARR_WEB_REVISION={revision}", result.stdout.splitlines())

    def test_both_commands_refuse_malformed_mixed_and_partial_records(self):
        record = release_record()
        fixture = {"testWebRevision": "a" * 40}
        duplicate = '{"testWebRevision":"' + "a" * 40 + '","testWebRevision":"' + "b" * 40 + '"}'
        invalid = ["", "null", "{", "{}", "[]", duplicate, json.dumps({"testWebRevision": "main"}),
                   json.dumps(fixture | {"extra": True}), json.dumps(fixture | record)]
        for key in record:
            invalid.append(json.dumps({k: value for k, value in record.items() if k != key}))
            invalid.append(json.dumps(record | {key: "invalid"}))
        for image in ["example.org/web@sha256:" + "a" * 64, "ghcr.io/" + record["webImage"],
                      "docker.io/" + record["webImage"], "streamarr/streamarr-web:latest",
                      "streamarr/streamarr-web:1.0.0", "streamarr/streamarr-web:1.0.1-SNAPSHOT",
                      "streamarr/streamarr-web:preview", record["webImage"].replace("@", ":latest@")]:
            invalid.append(json.dumps(record | {"webImage": image}))
        for raw, nightly in product(invalid, (False, True)):
            with self.subTest(record=raw, nightly=nightly):
                result = select(raw, nightly=nightly)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("record", result.stderr)
                self.assertEqual(result.stdout, "")

    def test_selection_fails_when_a_platform_is_missing_from_the_index(self):
        incomplete = [(), ("linux/amd64",), ("linux/arm64",), ("linux/amd64", "windows/arm64")]
        for platforms, nightly in product(incomplete, (False, True)):
            with self.subTest(platforms=platforms, nightly=nightly):
                result = select(json.dumps(release_record()), nightly=nightly, platforms=platforms)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("index", result.stderr)
                self.assertEqual(result.stdout, "")

    def test_release_settings_require_the_revision_on_the_pulled_image(self):
        record = release_record()
        for native, label, nightly in product(("amd64", "arm64"), (record["webRevision"], "b" * 40, ""), (False, True)):
            with self.subTest(native=native, label=label, nightly=nightly):
                labels = dict.fromkeys(("amd64", "arm64"), record["webRevision"])
                labels[native] = label
                result = select(json.dumps(record), nightly=nightly, native=native, labels=labels)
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

    def test_platform_override_checks_the_pulled_image_even_with_a_cached_native_image(self):
        record = release_record()
        good, bad = record["webRevision"], "b" * 40
        for arm, nightly in product((good, bad), (False, True)):
            with self.subTest(arm=arm, nightly=nightly):
                labels = {"amd64": bad if arm == good else good, "arm64": arm}
                result = select(json.dumps(record), nightly=nightly, labels=labels, requested="linux/arm64")
                if arm == good:
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertIn("STREAMARR_WEB_IMAGE=" + record["webImage"], result.stdout.splitlines())
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("webRevision", result.stderr)
                    self.assertEqual(result.stdout, "")

    def test_unavailable_index_cannot_generate_deployment_settings(self):
        for nightly in (False, True):
            with self.subTest(nightly=nightly):
                result = select(json.dumps(release_record()), nightly=nightly, available=False)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("pull", result.stderr)
                self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
