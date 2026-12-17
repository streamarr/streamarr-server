"""Check the images and storage selected by the deployment configuration."""

import json
import os
from pathlib import Path
import re
import shutil
import shlex
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4
from xml.etree import ElementTree

REPOSITORY = Path(__file__).resolve().parents[3]


class WorkerImageConfigurationTests(unittest.TestCase):
    def test_compose_uses_pin_when_loading_example_environment(self):
        reference = "streamarr/streamarr-transcode-worker:0.2.0-SNAPSHOT@sha256:" + "b" * 64
        with tempfile.TemporaryDirectory() as temporary:
            pin = Path(temporary) / "worker-image.env"
            pin.write_text("STREAMARR_WORKER_IMAGE=" + reference + "\n")

            result = subprocess.run(
                ["docker", "compose", "-f", "docker-compose.yml", "--env-file", str(pin), "--env-file", ".env.example",
                 "config", "--format", "json"],
                cwd=REPOSITORY, env=docker_environment(), capture_output=True, text=True,
                timeout=10, check=False,
            )

        self.assertEqual(result.returncode, 0)
        services = json.loads(result.stdout)["services"]
        self.assertEqual(services["transcode-worker"]["image"], reference)

    def test_renderer_uses_commented_pin_when_no_image_is_overridden(self):
        environment = dict(os.environ)
        environment.pop("STREAMARR_WORKER_IMAGE", None)
        reference = "streamarr/streamarr-transcode-worker:0.2.0-SNAPSHOT@sha256:" + "b" * 64
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            renderer = root / "deploy/kubernetes/render-deployment.py"
            renderer.parent.mkdir(parents=True)
            shutil.copyfile(REPOSITORY / "deploy/kubernetes/render-deployment.py", renderer)
            shutil.copyfile(
                REPOSITORY / "deploy/kubernetes/distributed-transcoding.yaml",
                renderer.with_name("distributed-transcoding.yaml"),
            )
            (root / "worker-image.env").write_text("# Published worker\n\nSTREAMARR_WORKER_IMAGE=" + reference + "\n")

            result = subprocess.run(
                ["python3", str(renderer)], env=environment,
                capture_output=True, text=True, timeout=10, check=False,
            )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("image: " + json.dumps(reference), result.stdout)
        self.assertNotIn("${STREAMARR_WORKER_IMAGE}", result.stdout)

    def test_renderer_rejects_invalid_pin_before_emitting_deployment(self):
        reference = "streamarr/streamarr-transcode-worker:0.2.0-SNAPSHOT@sha256:" + "b" * 64
        pins = ["STREAMARR_WORKER_IMAGE=worker:latest", "export STREAMARR_WORKER_IMAGE=" + reference,
                "STREAMARR_WORKER_IMAGE=" + reference + "\nSTREAMARR_WORKER_IMAGE=other:latest"]
        environment = dict(os.environ)
        environment.pop("STREAMARR_WORKER_IMAGE", None)
        for pin in pins:
            with self.subTest(pin=pin), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                renderer = root / "deploy/kubernetes/render-deployment.py"
                renderer.parent.mkdir(parents=True)
                shutil.copyfile(REPOSITORY / "deploy/kubernetes/render-deployment.py", renderer)
                shutil.copyfile(REPOSITORY / "deploy/kubernetes/distributed-transcoding.yaml",
                                renderer.with_name("distributed-transcoding.yaml"))
                (root / "worker-image.env").write_text(pin + "\n")
                result = subprocess.run(["python3", str(renderer)], env=environment,
                                        capture_output=True, text=True, timeout=10, check=False)
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn("worker-image.env", result.stderr)
            self.assertEqual(result.stdout, "")

    def test_renderer_preserves_explicit_worker_image(self):
        reference = "streamarr/streamarr-transcode-worker@sha256:" + "a" * 64
        environment = dict(os.environ, STREAMARR_WORKER_IMAGE=reference)

        result = subprocess.run(
            ["python3", str(REPOSITORY / "deploy/kubernetes/render-deployment.py")],
            env=environment, capture_output=True, text=True, timeout=10, check=False,
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("image: " + json.dumps(reference), result.stdout)
        self.assertNotIn("${STREAMARR_WORKER_IMAGE}", result.stdout)
        self.assertIn("kind: AuthorizationPolicy", result.stdout)

    def test_documented_observability_command_loads_the_worker_pin(self):
        command = next(line for line in (REPOSITORY / "docs/dev-setup.adoc").read_text().splitlines()
                       if line.startswith("docker compose") and "--profile observability" in line)
        arguments = shlex.split(command)
        arguments = arguments[:arguments.index("up")] + ["config", "--format", "json"]
        reference = "streamarr/streamarr-transcode-worker:0.2.0-SNAPSHOT@sha256:" + "c" * 64
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            shutil.copyfile(REPOSITORY / "docker-compose.yml", root / "docker-compose.yml")
            shutil.copyfile(REPOSITORY / ".env.example", root / ".env")
            (root / "worker-image.env").write_text("STREAMARR_WORKER_IMAGE=" + reference + "\n")
            result = subprocess.run(arguments, cwd=root, env=docker_environment(), capture_output=True,
                                    text=True, timeout=10, check=False)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout)["services"]["transcode-worker"]["image"], reference)

    def test_mesh_validation_rejects_missing_image_before_building_or_creating_a_cluster(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            script = root / "deploy/kubernetes/test/run-mesh-validation.sh"
            script.parent.mkdir(parents=True)
            shutil.copyfile(REPOSITORY / "deploy/kubernetes/test/run-mesh-validation.sh", script)
            build = root / "mvnw"
            build.write_text("#!/bin/sh\necho 'Unexpected build before image validation' >&2\nexit 93\n")
            build.chmod(0o755)
            docker = root / "docker"
            docker.write_text("#!/bin/sh\nexit 0\n")
            docker.chmod(0o755)
            environment = dict(os.environ, TMPDIR=temporary, PATH=temporary + ":" + os.environ["PATH"])
            environment.pop("STREAMARR_WORKER_IMAGE", None)
            environment.pop("WORKER_IMAGE", None)

            result = subprocess.run(
                ["bash", str(script)], env=environment, capture_output=True,
                text=True, timeout=10, check=False,
            )

            self.assertNotEqual(result.returncode, 0)
            self.assertIn("STREAMARR_WORKER_IMAGE", result.stderr)
            self.assertNotIn("Unexpected build", result.stderr)
            self.assertEqual(list(root.glob("streamarr-mesh.*")), [])


class ServerImageConfigurationTests(unittest.TestCase):
    def test_compose_runs_the_maven_version_when_no_server_image_is_set(self):
        version = ElementTree.parse(REPOSITORY / "pom.xml").getroot().findtext(
            "maven:version", default="", namespaces={"maven": "http://maven.apache.org/POM/4.0.0"})
        self.assertTrue(version, "pom.xml declares no project version")

        result = compose_config_with_example_environment({})

        self.assertEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout)["services"]["streamarr-server"]["image"],
                         "streamarr/streamarr-server:" + version)

    def test_compose_runs_the_server_image_when_one_is_set(self):
        reference = "streamarr/streamarr-server:0.2.0-SNAPSHOT@sha256:" + "d" * 64

        result = compose_config_with_example_environment({"STREAMARR_SERVER_IMAGE": reference})

        self.assertEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout)["services"]["streamarr-server"]["image"],
                         reference)

    def test_release_please_moves_the_compose_default_with_each_maven_version(self):
        package = json.loads((REPOSITORY / "release-please-config.json").read_text())["packages"]["."]
        default = next((line for line in (REPOSITORY / "docker-compose.yml").read_text().splitlines()
                        if "STREAMARR_SERVER_IMAGE" in line), "")

        self.assertIn({"type": "generic", "path": "docker-compose.yml"},
                      package.get("extra-files", []),
                      "Release Please would bump pom.xml but leave the Compose server image behind")
        self.assertIn("x-release-please-version", default,
                      "Release Please rewrites only lines marked x-release-please-version")


class ComposeStorageTests(unittest.TestCase):
    def test_compose_ignores_exported_application_settings(self):
        marker = uuid4().hex
        with patch.dict(os.environ, TMDB_API_TOKEN=marker, POSTGRES_PASSWORD=marker, STREAMARR_WORKER_ID=marker):
            result = compose_config_with_example_environment({})

        self.assertEqual(result.returncode, 0)
        self.assertFalse(any(marker in output for output in (result.stdout, result.stderr)),
                         "Compose inherited application settings")

    def test_worker_mounts_only_the_same_read_only_media_as_the_server(self):
        for media, expected in (("", "/srv/media"), ("/srv/example-media", "/srv/example-media")):
            with self.subTest(media=media):
                result = compose_config_with_example_environment({"STREAMARR_MEDIA_PATH": media})
                self.assertEqual(result.returncode, 0)
                services = json.loads(result.stdout)["services"]
                worker = services["transcode-worker"]
                self.assertEqual(len(worker.get("volumes", [])), 1)
                self.assertFalse(worker.get("volumes_from"))
                for name in ("streamarr-server", "transcode-worker"):
                    mounts = {mount["target"]: mount for mount in services[name]["volumes"]}
                    self.assertIn("/media", mounts, name)
                    self.assertEqual(mounts["/media"]["type"], "bind", name)
                    self.assertEqual(mounts["/media"]["source"], expected, name)
                    self.assertTrue(mounts["/media"].get("read_only"), name)

    def test_only_the_server_can_write_the_host_artwork_and_subtitle_folders(self):
        root = Path("/srv/streamarr")
        result = compose_config_with_example_environment({"STREAMARR_DATA_PATH": str(root)})
        self.assertEqual(result.returncode, 0)
        services = json.loads(result.stdout)["services"]

        for folder in (root / "artwork", root / "subtitles"):
            writers = {
                name for name, service in services.items()
                for mount in service.get("volumes", [])
                if mount["type"] == "bind" and not mount.get("read_only")
                and folder.is_relative_to(mount["source"])
            }
            self.assertEqual(writers, {"streamarr-server"}, folder)

    def test_server_can_write_fresh_named_volumes_at_startup(self):
        with tempfile.TemporaryDirectory(prefix="streamarr-storage-") as directory:
            root = Path(directory)
            override = root / "probe.yml"
            # Keep the storage dependencies and replace the JVM with a write as its image user.
            override.write_text("""\
services:
  streamarr-server:
    depends_on:
      postgres: !reset null
      prometheus: !reset null
      prepare-signing-key: !reset null
""")
            environment = docker_environment(
                STREAMARR_MEDIA_PATH=directory, STREAMARR_DATA_PATH="",
                STREAMARR_SERVER_IMAGE="busybox:1.37.0@sha256:"
                                       "a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec",
            )
            compose = ["docker", "compose", "-p", root.name, "-f", "docker-compose.yml",
                       "-f", str(override), "--env-file", "worker-image.env", "--env-file", ".env.example"]
            try:
                result = subprocess.run(
                    [*compose, "run", "--rm", "-T", "--user", "1002:1001", "--entrypoint", "sh",
                     "streamarr-server", "-ec",
                     'test -z "$TMDB_API_TOKEN" && touch "$IMAGE_STORAGE_PATH/test" "$SUBTITLE_STORAGE_PATH/test"'],
                    cwd=REPOSITORY, env=environment, capture_output=True, text=True, timeout=90, check=False,
                )
                self.assertEqual(result.returncode, 0, "The isolated first write failed")
            finally:
                subprocess.run([*compose, "down", "--volumes"], cwd=REPOSITORY, env=environment,
                               capture_output=True, timeout=30, check=True)

    def test_compose_passes_token_key_settings_to_the_server_only_when_set(self):
        names = ("AUTH_TOKEN_SIGNING_KEY", "AUTH_TOKEN_VERIFICATION_KEYS")
        configured = {name: uuid4().hex for name in names}
        for variables in (configured, {}):
            with self.subTest(configured=bool(variables)):
                result = compose_config_with_example_environment(variables)
                self.assertEqual(result.returncode, 0, result.stderr)
                services = json.loads(result.stdout)["services"]
                for service, settings in services.items():
                    environment = settings.get("environment") or {}
                    for name in names:
                        expected = variables.get(name) if service == "streamarr-server" else None
                        self.assertEqual(environment.get(name), expected, f"{service} {name}")

    def test_compose_creates_the_signing_key_once_where_the_server_reads_it(self):
        config_tree = re.search(r"optional:configtree:(\S+)",
                                (REPOSITORY / "src/main/resources/application.yml").read_text()).group(1)
        with tempfile.TemporaryDirectory(prefix="streamarr-signing-key-") as directory:
            root = Path(directory)
            override = root / "probe.yml"
            override.write_text("""\
services:
  streamarr-server:
    depends_on:
      postgres: !reset null
      prometheus: !reset null
""")
            # The server image adds the JVM and the application to this run image, which supplies
            # the Bash and OpenSSL that create the key.
            environment = docker_environment(
                STREAMARR_MEDIA_PATH=directory, STREAMARR_DATA_PATH="",
                STREAMARR_SERVER_IMAGE="paketobuildpacks/ubuntu-noble-run:0.0.177@sha256:"
                                       "c78684132265317344c0813c18dd7a7b0563a23560c8e0c57b1df14009d8b35f",
            )
            compose = ["docker", "compose", "-p", root.name, "-f", "docker-compose.yml",
                       "-f", str(override), "--env-file", "worker-image.env", "--env-file", ".env.example"]
            key_file = config_tree + "AUTH_TOKEN_SIGNING_KEY"

            def run(*arguments):
                return subprocess.run([*compose, "run", "--rm", "-T", *arguments], cwd=REPOSITORY,
                                      env=environment, capture_output=True, text=True, timeout=90, check=False)

            def as_server(script):
                return run("--user", "1002:1001", "--entrypoint", "bash", "streamarr-server",
                           "-euo", "pipefail", "-c", script, "key", key_file)

            read_key = ('base64 -d "$1" | openssl pkcs8 -inform DER -nocrypt | openssl pkey -noout -text'
                        ' | grep "NIST CURVE: P-256" >/dev/null; sha256sum "$1"')
            try:
                created = as_server(read_key)
                self.assertEqual(created.returncode, 0, created.stderr)

                rerun = run("prepare-signing-key")
                self.assertEqual(rerun.returncode, 0, rerun.stderr)
                kept = as_server(read_key)
                self.assertEqual(kept.returncode, 0, kept.stderr)
                self.assertEqual(kept.stdout, created.stdout, "A later start replaced the signing key")

                blanked = run("--entrypoint", "bash", "prepare-signing-key",
                              "-c", ": > /token-signing-key/AUTH_TOKEN_SIGNING_KEY")
                self.assertEqual(blanked.returncode, 0, blanked.stderr)
                rerun = run("prepare-signing-key")
                self.assertEqual(rerun.returncode, 0, rerun.stderr)
                still_blank = as_server('[[ -e $1 && ! -s $1 ]]')
                self.assertEqual(still_blank.returncode, 0, "A later start replaced a blank signing key")
            finally:
                subprocess.run([*compose, "down", "--volumes"], cwd=REPOSITORY, env=environment,
                               capture_output=True, timeout=30, check=True)

    def test_compose_mounts_the_database_and_server_files_on_writable_storage(self):
        for root in ("", "/srv/streamarr"):
            with self.subTest(data_path=root):
                result = compose_config_with_example_environment({"STREAMARR_DATA_PATH": root})
                self.assertEqual(result.returncode, 0)
                config = json.loads(result.stdout)
                services = config["services"]
                server = services["streamarr-server"]
                environment = server["environment"]
                for service, target, folder in (
                    (services["postgres"], "/var/lib/postgresql", "postgres-data"),
                    (server, environment["IMAGE_STORAGE_PATH"], "artwork"),
                    (server, environment["SUBTITLE_STORAGE_PATH"], "subtitles"),
                ):
                    mounts = {mount["target"]: mount for mount in service.get("volumes", [])}
                    self.assertIn(target, mounts, folder)
                    mount = mounts[target]
                    self.assertFalse(mount.get("read_only"), folder)
                    self.assertEqual(mount["type"], "bind" if root else "volume")
                    self.assertEqual(mount["source"], str(Path(root) / folder))
                    if not root:
                        self.assertIn(mount["source"], config["volumes"])


def docker_environment(**settings):
    # Shell settings override --env-file. Pass through only the Docker client environment.
    client = {"PATH", "HOME", "USERPROFILE", "SYSTEMROOT", "TMPDIR", "TEMP", "TMP",
              "XDG_CONFIG_HOME", "XDG_RUNTIME_DIR", "SSH_AUTH_SOCK"}
    return {key: value for key, value in os.environ.items()
            if key in client or key.startswith("DOCKER_")} | settings


def compose_config_with_example_environment(variables):
    return subprocess.run(
        ["docker", "compose", "-f", "docker-compose.yml", "--env-file", "worker-image.env",
         "--env-file", ".env.example", "config", "--format", "json"],
        cwd=REPOSITORY, env=docker_environment(**variables), capture_output=True, text=True,
        timeout=10, check=False,
    )


if __name__ == "__main__":
    unittest.main()
