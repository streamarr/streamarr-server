"""Check the Kubernetes resources that the Helm chart renders."""

import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from xml.etree import ElementTree

import yaml

REPOSITORY = Path(__file__).resolve().parents[3]
CHART = REPOSITORY / "deploy/kubernetes/streamarr"
NAMESPACE = "streamarr"
SERVER = "streamarr-server"
WORKER = "streamarr-transcode-worker"
WATCHER = "streamarr-library-watcher"
WORKER_SESSIONS = "streamarr-worker-sessions"
WEB = "streamarr-web"
WEB_IMAGE = "streamarr/streamarr-web@sha256:" + "a" * 64
WEB_REVISION = "b" * 40
BROWSER = ("--set-string", "web.image=" + WEB_IMAGE, "--set-string", "web.revision=" + WEB_REVISION,
           "--set-string", "publicUrl=https://streamarr.example.org",
           "--set-string", "gateway.hosts={streamarr.example.org}", "--set-string", "gateway.credentialName=streamarr-tls")
CONTAINERS = {WEB: "web", SERVER: "server", WORKER: "worker", WATCHER: "library-watcher"}
# A name override changes the NATS pods' name label, so the policies must still select them.
NATS_RENDERS = ((), ("--set", "nats.nameOverride=broker"))
# PostgreSQL runs outside the chart, so every installation names it.
POSTGRESQL = ("--set", "postgresql.url=jdbc:postgresql://postgresql:5432/streamarr")
NIGHTLY = REPOSITORY / "deploy/kubernetes/test"
# The HTTP-only nightly passes the values file and the three images under test.
NIGHTLY_INSTALL = ("--values", str(NIGHTLY / "nightly-values.yaml"),
                   "--set-string", "server.image=streamarr-server:nightly",
                   "--set-string", "worker.image=streamarr-transcode-worker:nightly",
                   "--set-string", "libraryWatcher.image=streamarr-library-watcher:nightly")


def setUpModule():
    # A fresh Helm, as in CI, has no chart repositories configured.
    with tempfile.TemporaryDirectory() as home:
        environment = os.environ | {name: str(Path(home) / name) for name in
                                    ("HELM_CONFIG_HOME", "HELM_CACHE_HOME", "HELM_DATA_HOME")}
        result = subprocess.run(["helm", "dependency", "update", str(CHART)], capture_output=True, text=True,
                                timeout=120, check=False, env=environment)
    if result.returncode != 0:
        raise RuntimeError("helm dependency update failed: " + result.stderr)


def template(*settings, namespace=NAMESPACE, postgresql=POSTGRESQL, browser=BROWSER):
    return subprocess.run(["helm", "template", "streamarr", str(CHART), "--namespace", namespace, *postgresql,
                           *browser, *settings],
                          capture_output=True, text=True, timeout=60, check=False)


def render(*settings, namespace=NAMESPACE, postgresql=POSTGRESQL, browser=BROWSER):
    result = template(*settings, namespace=namespace, postgresql=postgresql, browser=browser)
    if result.returncode != 0:
        raise AssertionError("helm template failed: " + result.stderr)
    return Resources([document for document in yaml.safe_load_all(result.stdout) if document])


class Resources:
    def __init__(self, documents):
        self.documents = documents

    def of_kind(self, kind):
        return [document for document in self.documents if document["kind"] == kind]

    def get(self, kind, name):
        matches = [document for document in self.of_kind(kind) if document["metadata"]["name"] == name]
        if len(matches) != 1:
            raise AssertionError(f"{kind}/{name} occurs {len(matches)} times")
        return matches[0]

    def pod(self, name):
        return self.get("Deployment", name)["spec"]["template"]["spec"]

    def container(self, name):
        return next(container for container in self.pod(name)["containers"]
                    if container["name"] == CONTAINERS[name])

    def environment(self, name):
        variables = self.container(name).get("env", [])
        names = [variable["name"] for variable in variables]
        repeated = sorted({variable for variable in names if names.count(variable) > 1})
        if repeated:
            raise AssertionError(f"Deployment/{name} sets {repeated} more than once")
        return {variable["name"]: variable for variable in variables}

    def values(self, name):
        return {key: variable.get("value") for key, variable in self.environment(name).items()}

    def mount(self, name, path):
        container, pod = self.container(name), self.pod(name)
        mount = next(mount for mount in container["volumeMounts"] if mount["mountPath"] == path)
        volume = next(volume for volume in pod["volumes"] if volume["name"] == mount["name"])
        return mount, volume


def nightly_fixtures():
    return Resources([document for document in yaml.safe_load_all((NIGHTLY / "nightly-fixtures.yaml").read_text())
                      if document])


def nightly_server_count():
    match = re.search(r"keys-per-server .* --servers (\d+)", (NIGHTLY / "run-nightly-suite.sh").read_text())
    if not match:
        raise AssertionError("run-nightly-suite.sh places no viewer on each server instance")
    return int(match.group(1))


def nightly_database_url():
    fixtures = nightly_fixtures()
    service = fixtures.get("Service", "postgresql")
    port = service["spec"]["ports"][0]["port"]
    database = next(variable["value"] for variable in fixtures.pod("postgresql")["containers"][0]["env"]
                    if variable["name"] == "POSTGRES_DB")
    return f"jdbc:postgresql://{service['metadata']['name']}:{port}/{database}"


def pod_labels(resources, name):
    return resources.get("Deployment", name)["spec"]["template"]["metadata"]["labels"]


def worker_session_policy(namespace=NAMESPACE):
    return {
        "selector": {"matchLabels": {"app.kubernetes.io/name": SERVER}},
        "action": "DENY",
        "rules": [{
            "from": [{"source": {"notPrincipals": [f"cluster.local/ns/{namespace}/sa/{WORKER}"]}}],
            "to": [{"operation": {"ports": ["9090"]}}],
        }],
    }


def worker_image_pin():
    assignments = [line.strip() for line in (REPOSITORY / "worker-image.env").read_text().splitlines()
                   if line.strip() and not line.lstrip().startswith("#")]
    if len(assignments) != 1:
        raise AssertionError(f"worker-image.env holds {len(assignments)} assignments")
    match = re.fullmatch(r"STREAMARR_WORKER_IMAGE=([A-Za-z0-9._:/-]+@sha256:[0-9a-f]{64})", assignments[0])
    if not match:
        raise AssertionError("worker-image.env must pin STREAMARR_WORKER_IMAGE to an unquoted sha256 digest")
    return match.group(1)


def nats_pod_labels(resources):
    return resources.get("StatefulSet", "streamarr-nats")["spec"]["template"]["metadata"]["labels"]


def selects(selector, labels):
    return selector.items() <= labels.items()


def application_settings():
    return yaml.safe_load((REPOSITORY / "src/main/resources/application.yml").read_text())


def gibibytes(quantity):
    match = re.fullmatch(r"(\d+)([GM])i", quantity)
    if not match:
        raise AssertionError(f"Unexpected quantity {quantity}")
    return int(match.group(1)) / {"G": 1, "M": 1024}[match.group(2)]


def pool_size_variable():
    setting = application_settings()["spring"]["datasource"]["hikari"]["maximum-pool-size"]
    match = re.fullmatch(r"\$\{(\w+):(\d+)\}", setting)
    if not match:
        raise AssertionError(f"Unexpected maximum-pool-size {setting}")
    return match.group(1), match.group(2)


def postgresql_settings(container):
    arguments = container.get("args", [])
    return dict(setting.split("=", 1) for flag, setting in zip(arguments, arguments[1:]) if flag == "-c")


def seconds(duration):
    match = re.fullmatch(r"(\d+)s", duration)
    if not match:
        raise AssertionError(f"Unexpected duration {duration}")
    return int(match.group(1))


class RoutingTests(unittest.TestCase):
    def test_browser_install_passes_strict_helm_lint(self):
        result = subprocess.run(["helm", "lint", "--strict", str(CHART), *POSTGRESQL, *BROWSER],
                                capture_output=True, text=True, timeout=60, check=False)

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_gateway_serves_the_static_web_release_by_default(self):
        resources = render()
        fallback = resources.get("VirtualService", SERVER)["spec"]["http"][-1]

        self.assertEqual(fallback, {"route": [{"destination": {"host": WEB, "port": {"number": 8080}}}]})
        service = resources.get("Service", WEB)["spec"]
        self.assertTrue(selects(service["selector"], pod_labels(resources, WEB)))
        self.assertFalse(selects(service["selector"], pod_labels(resources, SERVER)))
        self.assertEqual(service["ports"], [{"name": "http", "port": 8080, "targetPort": "http"}])
        web = resources.container(WEB)
        self.assertEqual(web["image"], WEB_IMAGE)
        self.assertEqual(resources.values(WEB), {"WEB_MODE": "static"})
        self.assertIn({"name": "http", "containerPort": 8080}, web["ports"])
        self.assertEqual(pod_labels(resources, WEB)["app.kubernetes.io/version"], WEB_REVISION)

    def test_web_index_allows_linux_nodes_of_either_architecture(self):
        for prefix in ("", "mirror.example/"):
            with self.subTest(prefix=prefix):
                resources = render("--set-string", "web.image=" + prefix + WEB_IMAGE)
                self.assertEqual(resources.container(WEB)["image"], prefix + WEB_IMAGE)
                selector = resources.pod(WEB).get("nodeSelector", {})
                for arch in ("amd64", "arm64"):
                    labels = {"kubernetes.io/os": "linux", "kubernetes.io/arch": arch}
                    self.assertTrue(selects(selector, labels), arch)

    def test_web_runs_restricted_without_server_credentials_or_media(self):
        resources = render()
        pod = resources.pod(WEB)
        web = resources.container(WEB)

        self.assertEqual(pod["serviceAccountName"], WEB)
        self.assertEqual(resources.get("ServiceAccount", WEB)["metadata"]["namespace"], NAMESPACE)
        self.assertFalse(pod.get("volumes"))
        self.assertIs(pod.get("automountServiceAccountToken"), False)
        self.assertEqual(web["securityContext"], {
            "runAsNonRoot": True, "runAsUser": 1000, "runAsGroup": 1000, "readOnlyRootFilesystem": True,
            "allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]},
            "seccompProfile": {"type": "RuntimeDefault"},
        })
        self.assertTrue({"cpu", "memory"} <= web["resources"]["requests"].keys())
        self.assertEqual(web["readinessProbe"]["httpGet"], {"path": "/", "port": "http"})

    def test_gateway_requires_a_single_https_origin_and_a_tls_secret(self):
        for key, value in (
            ("publicUrl", ""), ("publicUrl", "http://streamarr.example.org"),
            ("publicUrl", "https://streamarr.example.org/path"), ("publicUrl", "https://streamarr.example.org/"),
            ("publicUrl", "https://streamarr.example.org?query"), ("publicUrl", "https://user@streamarr.example.org"),
            ("publicUrl", "https://streamarr.example.org:0"), ("publicUrl", "https://streamarr.example.org:65536"),
            ("publicUrl", "https://streamarr.example.org:08443"),
            ("gateway.hosts", "{elsewhere.example.org}"), ("gateway.hosts", "{*}"),
            ("gateway.hosts", "{streamarr.example.org,*}"), ("gateway.hosts", "{}"),
            ("gateway.credentialName", ""), ("gateway.credentialName", "a." * 128 + "a"),
            ("gateway.credentialName", "bad name"),
        ):
            with self.subTest(key=key, value=value):
                result = template("--set-string", f"{key}={value}")

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(key, result.stderr)

    def test_gateway_rejects_an_invalid_hostname_even_when_both_values_match(self):
        for host in ("*", "*.example.org", "localhost", "127.0.0.1", "-bad.example.org", "bad..org",
                     "a" * 64 + ".org", ("a" * 63 + ".") * 4 + "org"):
            with self.subTest(host=host):
                result = template("--set-string", f"publicUrl=https://{host}",
                                  "--set-string", f"gateway.hosts={{{host}}}")

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("publicUrl", result.stderr)

    def test_every_server_instance_uses_the_public_origin_with_only_nonstandard_ports(self):
        for port, expected in (("", ""), (":443", ""), (":8443", ":8443")):
            with self.subTest(port=port):
                resources = render("--set-string", "publicUrl=https://streamarr.example.org" + port)

                self.assertEqual(resources.values(SERVER).get("STREAMARR_BASE_URL"),
                                 "https://streamarr.example.org" + expected)

    def test_web_requires_a_registry_digest_and_its_full_source_revision(self):
        for key, value in (
            ("web.image", ""), ("web.image", "streamarr/streamarr-web:latest"),
            ("web.image", "mirror.example/streamarr/streamarr-web:stable"),
            ("web.image", WEB_IMAGE[:-1]), ("web.image", "sha256:" + "a" * 64),
            ("web.image", "registry-example/" + WEB_IMAGE),
            ("web.image", WEB_IMAGE.replace("streamarr-web", "another")),
            ("web.image", "https://" + WEB_IMAGE), ("web.image", WEB_IMAGE + "junk"),
            ("web.revision", ""), ("web.revision", "main"), ("web.revision", "z" * 40),
            ("web.revision", WEB_REVISION[:-1]), ("web.revision", WEB_REVISION + "a"),
        ):
            with self.subTest(key=key, value=value):
                result = template("--set-string", f"{key}={value}")

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(key, result.stderr)

    def test_chart_does_not_silently_disable_the_web_client(self):
        for settings in ((), ("--set", "web.enabled=null"), ("--set", "web.enabled=0")):
            with self.subTest(settings=settings):
                result = template(*settings, browser=())

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("web.", result.stderr)

    def test_gateway_hashes_ps_to_send_one_playback_session_to_one_server_instance(self):
        resources = render()

        rule = resources.get("DestinationRule", SERVER)

        self.assertEqual(rule["spec"], {
            "host": SERVER,
            "trafficPolicy": {"loadBalancer": {"consistentHash": {"httpQueryParameterName": "ps"}}},
        })
        self.assertEqual(len(resources.of_kind("DestinationRule")), 1)

    def test_gateway_reserves_server_namespaces_before_the_web_fallback(self):
        spec = render().get("VirtualService", SERVER)["spec"]
        self.assertEqual(len(spec["http"]), 3, "Expected API, reserved namespaces and web fallback")
        api, private, _ = spec["http"]

        self.assertEqual(spec["gateways"], ["streamarr"])
        self.assertEqual(api, {
            "match": [{"uri": match} for match in (
                {"exact": "/api"}, {"prefix": "/api/"}, {"exact": "/graphql"},
                {"exact": "/.well-known/jwks.json"}, {"exact": "/actuator/health"}, {"prefix": "/actuator/health/"},
            )],
            "route": [{"destination": {"host": SERVER, "port": {"number": 8080}}}],
        }, "Forward directly with Istio's default retries, no rewrite, redirect, timeout or CORS policy")
        self.assertEqual(private, {
            "match": [{"uri": match} for match in (
                {"prefix": "/graphql/"}, {"exact": "/.well-known"}, {"prefix": "/.well-known/"},
                {"exact": "/actuator"}, {"prefix": "/actuator/"},
            )],
            "directResponse": {"status": 404},
        })

    def test_gateway_keeps_istio_default_retries_and_sets_no_response_timeout(self):
        service = render(browser=("--set", "web.enabled=false")).get("VirtualService", SERVER)

        routes = service["spec"]["http"]

        self.assertEqual(service["spec"]["gateways"], ["streamarr"])
        self.assertEqual(routes, [{"route": [{"destination": {"host": SERVER, "port": {"number": 8080}}}]}])

    def test_gateway_serves_http_without_web_for_the_non_browser_nightly_install(self):
        resources = render(*NIGHTLY_INSTALL, browser=(), postgresql=())
        self.assertNotIn("STREAMARR_BASE_URL", resources.values(SERVER))
        self.assertFalse([r for r in resources.documents if r["metadata"]["name"] == WEB])

        gateway = resources.get("Gateway", "streamarr")

        self.assertEqual(gateway["spec"], {
            "selector": {"istio": "ingressgateway"},
            "servers": [{"port": {"number": 80, "name": "http", "protocol": "HTTP"}, "hosts": ["*"]}],
        })
        self.assertEqual(resources.get("VirtualService", SERVER)["spec"]["hosts"], ["*"])

    def test_api_only_upgrade_keeps_https_without_a_web_release(self):
        resources = render("--set", "web.enabled=false", "--set-string", "gateway.hosts={api.example.org}",
                           "--set-string", "gateway.credentialName=existing-tls", browser=())

        self.assertEqual(resources.get("Gateway", "streamarr")["spec"]["servers"], [{
            "port": {"number": 443, "name": "https", "protocol": "HTTPS"},
            "hosts": ["api.example.org"],
            "tls": {"mode": "SIMPLE", "credentialName": "existing-tls"},
        }])
        service = resources.get("VirtualService", SERVER)["spec"]
        self.assertEqual(service["hosts"], ["api.example.org"])
        self.assertEqual(service["http"], [{"route": [{"destination": {"host": SERVER, "port": {"number": 8080}}}]}])
        self.assertNotIn("STREAMARR_BASE_URL", resources.values(SERVER))
        self.assertFalse([r for r in resources.documents if r["metadata"]["name"] == WEB])

    def test_gateway_serves_https_with_the_credential_when_one_is_set(self):
        resources = render()

        gateway = resources.get("Gateway", "streamarr")

        self.assertEqual(gateway["spec"]["servers"], [{
            "port": {"number": 443, "name": "https", "protocol": "HTTPS"},
            "hosts": ["streamarr.example.org"],
            "tls": {"mode": "SIMPLE", "credentialName": "streamarr-tls"},
        }])
        self.assertEqual(resources.get("VirtualService", SERVER)["spec"]["hosts"], ["streamarr.example.org"])

    def test_gateway_reaches_server_pods_through_their_http_port_only(self):
        resources = render()

        service = resources.get("Service", SERVER)

        self.assertNotIn("clusterIP", service["spec"])
        self.assertTrue(selects(service["spec"]["selector"], pod_labels(resources, SERVER)))
        self.assertEqual(service["spec"]["ports"], [{"name": "http", "port": 8080, "targetPort": "http"}])


class ServerTests(unittest.TestCase):
    def test_server_rolls_out_the_replica_count_from_values(self):
        for settings, replicas in (((), 2), (("--set", "server.replicas=3", "--set", "postgresql.maxConnections=128"), 3)):
            with self.subTest(replicas=replicas):
                spec = render(*settings).get("Deployment", SERVER)["spec"]

                self.assertEqual(spec["replicas"], replicas)
                self.assertEqual(spec["strategy"], {
                    "type": "RollingUpdate", "rollingUpdate": {"maxUnavailable": 0, "maxSurge": 1},
                })

    def test_server_readiness_depends_only_on_the_server_process(self):
        container = render().container(SERVER)
        ports = {port["name"]: port["containerPort"] for port in container["ports"]}
        readiness_group = (application_settings()["management"]["endpoint"]["health"]
                           .get("group", {}).get("readiness"))

        self.assertEqual(container["readinessProbe"]["httpGet"], {"path": "/actuator/health/readiness", "port": "http"})
        self.assertEqual(ports["http"], 8080)
        self.assertIsNone(readiness_group, "Spring's readiness group holds only the readiness state")

    def test_server_probes_through_the_actuator_health_groups(self):
        container = render().container(SERVER)

        self.assertEqual(container["startupProbe"]["httpGet"]["path"], "/actuator/health/liveness")
        self.assertEqual(container["livenessProbe"]["httpGet"]["path"], "/actuator/health/liveness")
        self.assertEqual(container["readinessProbe"]["httpGet"]["path"], "/actuator/health/readiness")

    def test_server_pod_waits_for_the_gateway_and_then_gets_the_compose_stop_time(self):
        resources = render()
        pod = resources.pod(SERVER)
        compose = yaml.safe_load((REPOSITORY / "docker-compose.yml").read_text())

        delay = resources.container(SERVER)["lifecycle"]["preStop"]["sleep"]["seconds"]

        self.assertEqual(delay, 5)
        self.assertEqual(pod["terminationGracePeriodSeconds"],
                         delay + seconds(compose["services"][SERVER]["stop_grace_period"]))

    def test_istio_proxy_outlives_the_server_as_a_native_sidecar(self):
        annotations = render().get("Deployment", SERVER)["spec"]["template"]["metadata"]["annotations"]

        self.assertEqual(annotations["sidecar.istio.io/nativeSidecar"], "true")

    def test_node_drain_evicts_at_most_one_server_pod_at_a_time(self):
        resources = render()

        budget = resources.get("PodDisruptionBudget", SERVER)

        self.assertEqual(set(budget["spec"]), {"maxUnavailable", "selector"})
        self.assertEqual(budget["spec"]["maxUnavailable"], 1)
        self.assertTrue(selects(budget["spec"]["selector"]["matchLabels"], pod_labels(resources, SERVER)))

    def test_each_server_pod_keeps_its_segments_in_its_own_empty_folder(self):
        resources = render()
        folder = resources.values(SERVER)["STREAMING_SEGMENT_BASE_PATH"]

        mount, volume = resources.mount(SERVER, folder)

        self.assertFalse(mount.get("readOnly", False))
        self.assertEqual(volume["emptyDir"], {})

    def test_server_pods_share_one_read_write_many_claim_for_artwork_and_subtitles(self):
        resources = render()
        values = resources.values(SERVER)

        mount, volume = resources.mount(SERVER, "/data")
        claim = resources.get("PersistentVolumeClaim", volume["persistentVolumeClaim"]["claimName"])

        self.assertEqual(volume["persistentVolumeClaim"]["claimName"], "streamarr-data")
        self.assertEqual(values["IMAGE_STORAGE_PATH"], "/data/artwork")
        self.assertEqual(values["SUBTITLE_STORAGE_PATH"], "/data/subtitles")
        self.assertFalse(mount.get("readOnly", False))
        self.assertFalse(volume["persistentVolumeClaim"].get("readOnly", False))
        self.assertEqual(claim["spec"]["accessModes"], ["ReadWriteMany"])
        self.assertEqual(claim["spec"]["resources"], {"requests": {"storage": "10Gi"}})
        self.assertNotIn("storageClassName", claim["spec"], "An empty class would turn off dynamic provisioning")

    def test_uninstall_keeps_the_shared_claim_whose_files_postgresql_still_names(self):
        resources = render()

        _, volume = resources.mount(SERVER, "/data")
        claim = resources.get("PersistentVolumeClaim", volume["persistentVolumeClaim"]["claimName"])

        self.assertEqual(claim["metadata"].get("annotations"), {"helm.sh/resource-policy": "keep"})

    def test_shared_claim_uses_the_storage_class_and_size_from_values(self):
        claim = render("--set", "sharedStorage.storageClassName=nfs-client",
                       "--set", "sharedStorage.size=50Gi").get("PersistentVolumeClaim", "streamarr-data")

        self.assertEqual(claim["spec"]["storageClassName"], "nfs-client")
        self.assertEqual(claim["spec"]["resources"], {"requests": {"storage": "50Gi"}})

    def test_every_server_pod_mounts_the_token_signing_key_from_one_secret_at_the_config_tree(self):
        config_tree = application_settings()["spring"]["config"]["import"].removeprefix("optional:configtree:")
        for settings, secret_name in (((), "streamarr-token-signing-key"),
                                      (("--set", "tokenSigningKey.secretName=other-key"), "other-key")):
            with self.subTest(secret=secret_name):
                resources = render(*settings)

                mount, volume = resources.mount(SERVER, config_tree.rstrip("/"))
                secret = volume["secret"]
                default_mode = secret.get("defaultMode", 0o644)

                self.assertTrue(mount["readOnly"])
                self.assertEqual(secret["secretName"], secret_name)
                self.assertEqual([item["path"] for item in secret["items"]], ["AUTH_TOKEN_SIGNING_KEY"])
                for item in secret["items"]:
                    self.assertEqual(item.get("mode", default_mode) & 0o7, 0, "other users' access")

    def test_server_reaches_postgresql_named_in_values_with_credentials_from_its_secret(self):
        resources = render("--set", "postgresql.url=jdbc:postgresql://db.example:5432/streamarr",
                           "--set", "postgresql.credentialsSecretName=db-credentials")

        environment = resources.environment(SERVER)

        self.assertEqual(environment["SPRING_DATASOURCE_URL"]["value"], "jdbc:postgresql://db.example:5432/streamarr")
        for name, key in (("SPRING_DATASOURCE_USERNAME", "username"), ("SPRING_DATASOURCE_PASSWORD", "password")):
            self.assertEqual(environment[name], {
                "name": name, "valueFrom": {"secretKeyRef": {"name": "db-credentials", "key": key}},
            })

    def test_chart_refuses_to_render_without_a_postgresql_url(self):
        result = template("--set", "postgresql.url=")

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("postgresql.url", result.stderr)


class ServerJvmOptionsTests(unittest.TestCase):
    def test_server_jvm_options_from_values_reach_the_server(self):
        for settings, options in (((), None), (("--set", "server.javaToolOptions=-XX:MaxDirectMemorySize=512M"),
                                               "-XX:MaxDirectMemorySize=512M")):
            with self.subTest(options=options):
                self.assertEqual(render(*settings).values(SERVER).get("JAVA_TOOL_OPTIONS"), options)


class ConnectionBudgetTests(unittest.TestCase):
    def test_chart_names_each_count_that_is_not_a_positive_integer(self):
        # Helm or Kubernetes reads a number from several of these, and not always the same one.
        malformed = (("--set", "0"), ("--set", "-1"), ("--set", "null"), ("--set", "nope"), ("--set", "3e0"),
                     ("--set", "08"), ("--set-string", " 3 "), ("--set-json", "3.5"), ("--set", "9223372036854775807"))
        for key in ("server.replicas", "server.connectionPoolSize", "postgresql.maxConnections"):
            for flag, value in malformed:
                with self.subTest(key=key, value=value):
                    result = template(flag, f"{key}={value}")

                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(f"{key} must be a positive integer", result.stderr)

    def test_values_file_pool_size_with_a_quoted_leading_zero_is_refused(self):
        with tempfile.TemporaryDirectory() as folder:
            values = Path(folder) / "values.yaml"
            values.write_text('server:\n  connectionPoolSize: "030"\n')

            result = template("--values", str(values))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("server.connectionPoolSize must be a positive integer", result.stderr)

    def test_values_file_pool_size_with_an_unquoted_leading_zero_reaches_the_server_as_octal(self):
        with tempfile.TemporaryDirectory() as folder:
            values = Path(folder) / "values.yaml"
            values.write_text("server:\n  connectionPoolSize: 030\n")

            environment = render("--values", str(values)).values(SERVER)

        self.assertEqual(environment.get(pool_size_variable()[0]), "24", "Helm reads 030 in a values file as octal")

    def test_server_pool_size_from_values_reaches_the_variable_that_the_server_reads(self):
        variable, server_default = pool_size_variable()
        for settings, size in (((), server_default), (("--set", "server.connectionPoolSize=20"), "20")):
            with self.subTest(size=size):
                values = render(*settings).values(SERVER)

                self.assertEqual(values.get(variable), size)

    def test_default_chart_renders_against_the_postgresql_default_connection_limit(self):
        result = template()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(yaml.safe_load((CHART / "values.yaml").read_text())["postgresql"].get("maxConnections"), 100)

    def test_chart_refuses_to_render_when_server_pods_and_a_surge_pod_need_more_connections_than_postgresql_allows(self):
        result = template("--set", "server.replicas=3")

        self.assertNotEqual(result.returncode, 0)
        for detail in ("128", "server.replicas", "server.connectionPoolSize", "postgresql.maxConnections"):
            self.assertIn(detail, result.stderr)

    def test_chart_accepts_exactly_the_connections_that_the_documented_rule_needs(self):
        surge, headroom = documented_connection_budget()
        needed = (4 + surge) * 10 + headroom
        pods = ("--set", "server.replicas=4", "--set", "server.connectionPoolSize=10")

        fits = template(*pods, "--set", f"postgresql.maxConnections={needed}")
        exceeds = template(*pods, "--set", f"postgresql.maxConnections={needed - 1}")

        self.assertEqual(render().get("Deployment", SERVER)["spec"]["strategy"]["rollingUpdate"]["maxSurge"], surge)
        self.assertEqual(fits.returncode, 0, fits.stderr)
        self.assertNotEqual(exceeds.returncode, 0, f"{needed - 1} connections are one too few")


class WorkerSessionTests(unittest.TestCase):
    def test_workers_resolve_every_server_pod_through_a_headless_service_before_it_is_ready(self):
        resources = render()

        service = resources.get("Service", WORKER_SESSIONS)

        self.assertEqual(service["spec"]["clusterIP"], "None")
        self.assertTrue(service["spec"]["publishNotReadyAddresses"])
        self.assertTrue(selects(service["spec"]["selector"], pod_labels(resources, SERVER)))
        self.assertEqual(service["spec"]["ports"], [
            {"name": "worker-grpc", "appProtocol": "grpc", "port": 9090, "targetPort": "worker-grpc"},
        ])
        self.assertEqual(resources.values(WORKER)["TRANSCODE_WORKER_CONTROL_PLANE_HOST"], WORKER_SESSIONS)

    def test_kubernetes_workers_delegate_transport_protection_to_the_mesh(self):
        resources = render()
        server, worker = resources.values(SERVER), resources.values(WORKER)
        ports = {port["name"]: port["containerPort"] for port in resources.container(SERVER)["ports"]}

        self.assertEqual(server["STREAMING_WORKER_SESSION_ADDRESS"], "0.0.0.0")
        self.assertEqual(server["STREAMING_WORKER_SESSION_PORT"], "9090")
        self.assertEqual(ports["worker-grpc"], 9090)
        self.assertFalse([name for name in server if "TLS" in name or name.endswith("ENABLED")])
        self.assertEqual(worker["TRANSCODE_WORKER_CONTROL_PLANE_PORT"], "9090")
        self.assertFalse([name for name in worker if "TLS" in name or "PLAINTEXT" in name])

    def test_worker_session_port_requires_strict_mutual_tls_and_the_worker_service_account(self):
        resources = render()

        authentication = resources.get("PeerAuthentication", WORKER_SESSIONS)
        authorization = resources.get("AuthorizationPolicy", WORKER_SESSIONS)

        self.assertEqual(authentication["spec"], {
            "selector": {"matchLabels": {"app.kubernetes.io/name": SERVER}},
            "portLevelMtls": {"9090": {"mode": "STRICT"}},
        })
        self.assertEqual(authorization["spec"], worker_session_policy())
        self.assertTrue(selects(authorization["spec"]["selector"]["matchLabels"], pod_labels(resources, SERVER)))

    def test_worker_session_policy_names_the_worker_account_in_the_release_namespace(self):
        authorization = render(namespace="media").get("AuthorizationPolicy", WORKER_SESSIONS)

        self.assertEqual(authorization["spec"]["rules"][0]["from"][0]["source"]["notPrincipals"],
                         ["cluster.local/ns/media/sa/" + WORKER])


class WorkerTests(unittest.TestCase):
    def test_worker_probes_its_actuator_groups_on_its_management_port(self):
        resources = render()
        container = resources.container(WORKER)

        self.assertEqual(container["livenessProbe"]["httpGet"], {"path": "/actuator/health/liveness",
                                                                  "port": "http-health"})
        self.assertEqual(container["readinessProbe"]["httpGet"], {"path": "/actuator/health/readiness",
                                                                   "port": "http-health"})
        self.assertIn({"name": "http-health", "containerPort": 9091}, container["ports"])
        self.assertEqual(resources.values(WORKER)["SERVER_PORT"], "9091")

    def test_worker_sizes_its_jvm_processor_count_from_its_cpu_request(self):
        environment = render().environment(WORKER)
        names = list(environment)

        self.assertLess(names.index("CPU_REQUEST"), names.index("JAVA_TOOL_OPTIONS"))
        self.assertEqual(environment["CPU_REQUEST"]["valueFrom"],
                         {"resourceFieldRef": {"resource": "requests.cpu", "divisor": "1"}})
        self.assertEqual(environment["JAVA_TOOL_OPTIONS"]["value"], "-XX:ActiveProcessorCount=$(CPU_REQUEST)")

    def test_worker_requests_at_least_two_cpus(self):
        cpu = str(render().container(WORKER)["resources"]["requests"]["cpu"])

        millicores = int(cpu[:-1]) if cpu.endswith("m") else round(float(cpu) * 1000)

        self.assertGreaterEqual(millicores, 2000)

    def test_worker_memory_limit_is_at_least_3_gib_to_fit_an_encode_beside_two_stream_copies(self):
        limit = render().container(WORKER)["resources"]["limits"]["memory"]

        self.assertGreaterEqual(gibibytes(limit), 3)

    def test_each_worker_pod_claims_its_pod_uid_as_its_worker_id(self):
        resources = render()

        identity = resources.environment(WORKER)["TRANSCODE_WORKER_ID"]

        self.assertEqual(identity, {"name": "TRANSCODE_WORKER_ID",
                                    "valueFrom": {"fieldRef": {"fieldPath": "metadata.uid"}}})
        self.assertEqual(resources.get("Deployment", WORKER)["spec"]["replicas"], 2)

    def test_worker_pod_runs_one_container_named_worker(self):
        names = [container["name"] for container in render().pod(WORKER)["containers"]]

        self.assertEqual(names.count("worker"), 1)

    def test_worker_runs_the_pinned_image_unless_values_name_another(self):
        reference = "streamarr/streamarr-transcode-worker@sha256:" + "a" * 64

        overridden = render("--set", "worker.image=" + reference)

        self.assertEqual(render().container(WORKER)["image"], worker_image_pin())
        self.assertEqual(overridden.container(WORKER)["image"], reference)
        self.assertEqual(overridden.get("AuthorizationPolicy", WORKER_SESSIONS)["spec"], worker_session_policy())


class LibraryWatcherTests(unittest.TestCase):
    def test_one_library_watcher_runs_the_image_from_values(self):
        resources = render("--set", "libraryWatcher.image=example/watcher:1.2.3")

        deployment = resources.get("Deployment", WATCHER)

        self.assertEqual(deployment["spec"]["replicas"], 1)
        self.assertEqual(resources.container(WATCHER)["image"], "example/watcher:1.2.3")
        self.assertEqual(resources.pod(WATCHER)["serviceAccountName"], WATCHER)


class SharedSettingsTests(unittest.TestCase):
    def test_server_worker_and_watcher_mount_the_library_read_only_at_the_same_path(self):
        resources = render("--set", "library.claimName=nas-media")

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                mount, volume = resources.mount(name, "/media")

                self.assertTrue(mount["readOnly"])
                self.assertEqual(volume["persistentVolumeClaim"], {"claimName": "nas-media", "readOnly": True})

    def test_server_and_workers_map_the_library_to_the_same_source_namespace(self):
        resources = render()
        server, worker = resources.values(SERVER), resources.values(WORKER)

        self.assertEqual(server["STREAMING_REMOTE_SOURCE_ROOT"], "/media")
        self.assertEqual(worker["TRANSCODE_WORKER_SOURCE_ROOT"], "/media")
        self.assertEqual(server["STREAMING_REMOTE_SOURCE_NAMESPACE_ID"], worker["TRANSCODE_WORKER_SOURCE_NAMESPACE_ID"])

    def test_every_workload_declares_resource_requests(self):
        resources = render()

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                self.assertTrue({"cpu", "memory"} <= resources.container(name)["resources"]["requests"].keys())

    def test_every_workload_meets_the_restricted_pod_security_profile(self):
        resources = render()

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                context = resources.container(name)["securityContext"]

                self.assertTrue(context["runAsNonRoot"])
                self.assertFalse(context["allowPrivilegeEscalation"])
                self.assertEqual(context["capabilities"], {"drop": ["ALL"]})
                self.assertEqual(context["seccompProfile"], {"type": "RuntimeDefault"})

    def test_every_workload_runs_under_its_own_service_account(self):
        resources = render()

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                self.assertEqual(resources.pod(name)["serviceAccountName"], name)
                self.assertEqual(resources.get("ServiceAccount", name)["metadata"]["namespace"], NAMESPACE)

    def test_every_workload_pins_an_explicit_image_tag(self):
        resources = render()

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                self.assertNotRegex(resources.container(name)["image"], r":latest(@|$)")

    def test_no_workload_sets_an_environment_variable_twice(self):
        resources = render()

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                self.assertTrue(resources.environment(name))

    def test_every_official_process_keeps_its_image_utf8_locale(self):
        resources = render()

        for name in (SERVER, WORKER, WATCHER):
            with self.subTest(deployment=name):
                self.assertFalse({"LC_ALL", "LC_CTYPE", "LANG"} & resources.values(name).keys())

    def test_namespace_injects_the_istio_sidecar_into_every_pod(self):
        namespace = render().get("Namespace", NAMESPACE)

        self.assertEqual(namespace["metadata"]["labels"]["istio-injection"], "enabled")

    def test_uninstall_keeps_the_namespace_with_its_secrets_and_the_release_record(self):
        namespace = render().get("Namespace", NAMESPACE)

        self.assertEqual(namespace["metadata"]["annotations"], {"helm.sh/resource-policy": "keep"})

    def test_server_runs_the_maven_version_unless_values_name_another_image(self):
        version = ElementTree.parse(REPOSITORY / "pom.xml").getroot().findtext(
            "maven:version", default="", namespaces={"maven": "http://maven.apache.org/POM/4.0.0"})
        reference = "streamarr/streamarr-server:0.2.0@sha256:" + "d" * 64

        self.assertTrue(version, "pom.xml declares no project version")
        self.assertEqual(render().container(SERVER)["image"], "streamarr/streamarr-server:" + version)
        self.assertEqual(render("--set", "server.image=" + reference).container(SERVER)["image"], reference)

    def test_release_please_moves_the_chart_and_its_server_image_with_each_maven_version(self):
        package = json.loads((REPOSITORY / "release-please-config.json").read_text())["packages"]["."]
        marked = {
            "Chart.yaml": [line for line in (CHART / "Chart.yaml").read_text().splitlines()
                           if line.startswith(("version:", "appVersion:"))],
            "values.yaml": [line for line in (CHART / "values.yaml").read_text().splitlines()
                            if "streamarr/streamarr-server:" in line],
        }

        for file, lines in marked.items():
            with self.subTest(file=file):
                self.assertIn({"type": "generic", "path": "deploy/kubernetes/streamarr/" + file},
                              package.get("extra-files", []))
                self.assertTrue(lines)
                for line in lines:
                    self.assertIn("x-release-please-version", line)


class NatsTests(unittest.TestCase):
    def test_server_and_watcher_connect_to_the_nats_client_port(self):
        resources = render()
        service = resources.get("Service", "streamarr-nats")
        port = next(port for port in service["spec"]["ports"] if port["name"] == "nats")

        for name in (SERVER, WATCHER):
            with self.subTest(deployment=name):
                self.assertEqual(resources.values(name)["NATS_URL"], f"nats://streamarr-nats:{port['port']}")

        self.assertEqual(port["appProtocol"], "tcp")

    def test_nats_keeps_messages_in_jetstream_without_its_own_tls(self):
        resources = render()

        configuration = resources.get("ConfigMap", "streamarr-nats-config")["data"]["nats.conf"]

        self.assertIn('"jetstream"', configuration)
        self.assertNotIn('"tls"', configuration)
        self.assertFalse([document for document in resources.documents
                          if document["metadata"]["name"].startswith("streamarr-nats-box")])

    def test_nats_keeps_its_jetstream_store_on_a_claim_that_outlives_its_pod(self):
        resources = render()
        nats = resources.get("StatefulSet", "streamarr-nats")
        configuration = resources.get("ConfigMap", "streamarr-nats-config")["data"]["nats.conf"]
        store = re.search(r'"store_dir": "([^"]+)"', configuration)
        claims = [template["metadata"]["name"] for template in nats["spec"].get("volumeClaimTemplates") or []]

        container = next(container for container in nats["spec"]["template"]["spec"]["containers"]
                         if container["name"] == "nats")
        mounts = [mount["name"] for mount in container["volumeMounts"] if store and mount["mountPath"] == store.group(1)]

        self.assertIsNotNone(store, "JetStream keeps no file store")
        self.assertEqual(len(mounts), 1)
        self.assertIn(mounts[0], claims)

    def test_mesh_requires_mutual_tls_for_every_connection_to_nats(self):
        for settings in NATS_RENDERS:
            with self.subTest(settings=settings):
                resources = render(*settings)

                authentication = resources.get("PeerAuthentication", "streamarr-nats")

                self.assertEqual(authentication["spec"]["mtls"], {"mode": "STRICT"})
                self.assertEqual(set(authentication["spec"]), {"selector", "mtls"})
                self.assertTrue(selects(authentication["spec"]["selector"]["matchLabels"], nats_pod_labels(resources)))

    def test_mesh_denies_nats_to_every_account_but_the_server_and_watcher(self):
        for settings, namespace in [(settings, NAMESPACE) for settings in NATS_RENDERS] + [((), "media")]:
            with self.subTest(settings=settings, namespace=namespace):
                resources = render(*settings, namespace=namespace)
                clients = [f"cluster.local/ns/{namespace}/sa/{name}" for name in (SERVER, WATCHER)]

                policies = [policy for policy in resources.of_kind("AuthorizationPolicy")
                            if selects(policy["spec"]["selector"]["matchLabels"], nats_pod_labels(resources))]

                self.assertEqual([policy["spec"] for policy in policies], [{
                    "selector": {"matchLabels": {"app.kubernetes.io/instance": "streamarr",
                                                 "app.kubernetes.io/component": "nats"}},
                    "action": "DENY",
                    "rules": [{"from": [{"source": {"notPrincipals": clients}}]}],
                }])
                self.assertNotIn(f"cluster.local/ns/{namespace}/sa/{WORKER}", clients)
                for name in (SERVER, WORKER, WATCHER):
                    self.assertFalse(selects(policies[0]["spec"]["selector"]["matchLabels"],
                                             pod_labels(resources, name)))


class NightlyValuesTests(unittest.TestCase):
    def test_nightly_install_runs_one_server_instance_for_each_viewer_that_the_suite_places(self):
        deployment = render(*NIGHTLY_INSTALL, postgresql=()).get("Deployment", SERVER)

        self.assertEqual(deployment["spec"]["replicas"], nightly_server_count())

    def test_nightly_install_connects_the_server_instances_to_the_fixture_postgresql(self):
        values = render(*NIGHTLY_INSTALL, postgresql=()).values(SERVER)

        self.assertEqual(values["SPRING_DATASOURCE_URL"], nightly_database_url())

    def test_nightly_install_puts_the_shared_claim_on_the_fixture_volume_that_can_hold_it(self):
        claim = render(*NIGHTLY_INSTALL, postgresql=()).get("PersistentVolumeClaim", "streamarr-data")

        volume = nightly_fixtures().get("PersistentVolume", "streamarr-nightly-data")

        self.assertEqual(claim["spec"]["storageClassName"], volume["spec"]["storageClassName"])
        self.assertEqual(claim["spec"]["accessModes"], volume["spec"]["accessModes"])
        self.assertLessEqual(gibibytes(claim["spec"]["resources"]["requests"]["storage"]),
                             gibibytes(volume["spec"]["capacity"]["storage"]))

    def test_nightly_values_pass_the_fixture_postgresql_connection_limit_to_the_chart(self):
        values = yaml.safe_load((NIGHTLY / "nightly-values.yaml").read_text())

        postgresql = nightly_fixtures().pod("postgresql")["containers"][0]

        self.assertEqual(postgresql_settings(postgresql).get("max_connections"),
                         str(values["postgresql"].get("maxConnections")))

    def test_nightly_postgresql_allows_a_surge_pod_beside_the_nightly_server_pods_with_default_pools(self):
        variable, server_default = pool_size_variable()
        surge, headroom = documented_connection_budget()
        needed = (nightly_server_count() + surge) * int(server_default) + headroom
        limit = postgresql_settings(nightly_fixtures().pod("postgresql")["containers"][0]).get("max_connections")

        resources = render(*NIGHTLY_INSTALL, postgresql=())
        one_short = template(*NIGHTLY_INSTALL, "--set", f"postgresql.maxConnections={needed - 1}", postgresql=())

        self.assertEqual(resources.get("Deployment", SERVER)["spec"]["replicas"], nightly_server_count())
        self.assertEqual(resources.values(SERVER).get(variable), server_default)
        self.assertGreaterEqual(int(limit), needed)
        self.assertNotEqual(one_short.returncode, 0, f"{needed - 1} connections are one too few")


class ReleaseGuideTests(unittest.TestCase):
    def select(self, scenario, *, mode="kind"):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "deploy").symlink_to(REPOSITORY / "deploy")
            (root / "web-image.json").write_text(json.dumps({
                "webImage": WEB_IMAGE, "webRevision": WEB_REVISION,
                "serverRevision": "c" * 40, "serverManifest": "sha256:" + "d" * 64,
            }))
            fixture = """set -euo pipefail
git() {
  if [[ $1 == rev-parse ]]; then echo "$fixture_checkout"; fi
  if [[ $1 == status && $scenario == modified-chart ]]; then echo " M deploy/kubernetes/streamarr/values.yaml"; fi
}
docker() {
  case "$1" in
    info)
      if [[ $scenario == containerd ]]; then echo '[["driver-type","io.containerd.snapshotter.v1"]]'; else echo '[]'; fi ;;
    pull) touch pulled; [[ $scenario != failed-pull ]] ;;
    image)
      if [[ $3 == "$SERVER_IMAGE" ]]; then echo "$server"; else echo "$web"; fi ;;
    *) return 1 ;;
  esac
}
"""
            script = fixture + guide_listing("kubernetes-release") + """
check_helm_release "$mode"
touch activated
test -s "$WEB_VALUES"
test "$STREAMARR_WEB_IMAGE" = "$index"
test "$STREAMARR_WEB_REVISION" = "$expected"
"""
            env = dict(os.environ, TMPDIR=folder, scenario=scenario, mode=mode, server="e" * 40, fixture_checkout="e" * 40,
                       index=WEB_IMAGE, web=WEB_REVISION, expected=WEB_REVISION,
                       SERVER_IMAGE="example/server@sha256:" + "f" * 64)
            if scenario == "wrong-checkout":
                env["fixture_checkout"] = "c" * 40
            if scenario == "moving-tag":
                env["SERVER_IMAGE"] = "example/server:latest"
            if scenario == "wrong-web":
                env["web"] = "0" * 40
            result = subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True,
                                    timeout=10, check=False)
            self.assertEqual(result.returncode == 0, (root / "activated").exists(),
                             "Only successful selection should reach activation. " + result.stderr)
            return result, (root / "pulled").exists()

    def test_kind_stops_before_pulls_when_docker_uses_the_containerd_store(self):
        result, pulled = self.select("containerd")

        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(pulled)
        self.assertIn("classic", result.stderr)

    def test_kind_selects_the_web_release_for_a_later_server_on_the_classic_store(self):
        result, pulled = self.select("classic")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(pulled)

    def test_install_accepts_the_release_on_a_containerd_host(self):
        result, pulled = self.select("containerd", mode="install")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(pulled)

    def test_failed_release_checks_stop_a_strict_script_before_activation(self):
        for scenario in ("moving-tag", "wrong-checkout", "modified-chart", "failed-pull", "wrong-web"):
            with self.subTest(scenario=scenario):
                result, _ = self.select(scenario)

                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(result.stderr.strip())


class GpuGuideTests(unittest.TestCase):
    def test_gpu_patch_adds_a_gpu_and_the_nvenc_driver_capabilities_to_the_chart_worker(self):
        patch = yaml.safe_load(guide_listing("kubernetes-nvidia-gpu"))
        worker = patch["spec"]["template"]["spec"]["containers"][0]

        self.assertEqual(patch["metadata"]["name"], WORKER)
        self.assertEqual(worker["name"], render().container(WORKER)["name"])
        self.assertEqual(worker["resources"]["limits"]["nvidia.com/gpu"], 1)
        self.assertIn({"name": "NVIDIA_DRIVER_CAPABILITIES", "value": "compute,video,utility"}, worker["env"])


def documented_connection_budget():
    rule = guide_listing("postgresql-connection-budget")
    match = re.fullmatch(r"\(server\.replicas \+ (\d+)\) × server\.connectionPoolSize \+ (\d+) "
                         r"≤ postgresql\.maxConnections", rule)
    if not match:
        raise AssertionError(f"Unexpected connection budget {rule}")
    return int(match.group(1)), int(match.group(2))


def guide_listing(identifier):
    lines = (REPOSITORY / "docs/distributed-transcoding.adoc").read_text().splitlines()
    start = next(index for index, line in enumerate(lines) if line.startswith(f"[source#{identifier},")) + 2
    if lines[start - 1] != "----":
        raise AssertionError(f"Listing {identifier} does not open with ----")
    return "\n".join(lines[start:lines.index("----", start)])


if __name__ == "__main__":
    unittest.main()
