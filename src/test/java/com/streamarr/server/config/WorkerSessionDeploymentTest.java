package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Worker Session Deployment Tests")
class WorkerSessionDeploymentTest {

  @Test
  @DisplayName("Should require native image validation when the worker pin changes")
  void shouldRequireNativeImageValidationWhenWorkerPinChanges() throws IOException {
    var mapper = new ObjectMapper();
    var workflow =
        mapper.valueToTree(new Yaml().load(Files.readString(Path.of(".github/workflows/ci.yml"))));
    var filter =
        StreamSupport.stream(
                workflow.path("jobs").path("changes").path("steps").spliterator(), false)
            .filter(step -> "filter".equals(step.path("id").asString()))
            .findFirst()
            .orElseThrow();
    var configuration =
        mapper.valueToTree(new Yaml().load(filter.path("with").path("filters").asString()));
    var patterns =
        StreamSupport.stream(configuration.path("packaging").spliterator(), false)
            .map(JsonNode::asString)
            .toList();

    assertThat(patterns)
        .anyMatch(
            pattern ->
                FileSystems.getDefault()
                    .getPathMatcher("glob:" + pattern)
                    .matches(Path.of("worker-image.env")));
  }

  @Test
  @DisplayName("Should share the server network when using the default Compose worker")
  void shouldShareServerNetworkWhenUsingDefaultComposeWorker() throws IOException {
    var deployment =
        new ObjectMapper()
            .valueToTree(new Yaml().load(Files.readString(Path.of("docker-compose.yml"))));
    var services = deployment.path("services");
    var server = services.path("streamarr-server");
    var worker = services.path("transcode-worker");
    var environment = worker.path("environment");

    assertThat(worker.path("network_mode").asString()).isEqualTo("service:streamarr-server");
    assertThat(worker.path("image").asString())
        .isEqualTo(
            "${STREAMARR_WORKER_IMAGE:?Set STREAMARR_WORKER_IMAGE to the verified standalone worker image}");
    assertThat(worker.has("entrypoint")).isFalse();
    assertThat(environment.has("TRANSCODE_WORKER_PLAINTEXT")).isFalse();
    assertThat(environment.path("TRANSCODE_WORKER_CONTROL_PLANE_HOST").asString())
        .isEqualTo("127.0.0.1");
    assertThat(environment.path("TRANSCODE_WORKER_CONTROL_PLANE_PORT"))
        .isEqualTo(server.path("environment").path("STREAMING_WORKER_SESSION_PORT"));
    assertThat(server.path("environment").has("STREAMING_WORKER_SESSION_LOOPBACK_ENABLED"))
        .isFalse();
    assertThat(worker.has("ports")).isFalse();
  }

  @Test
  @DisplayName("Should keep artwork and subtitles on a claim when Kubernetes replaces the server")
  void shouldKeepArtworkAndSubtitlesOnAClaimWhenKubernetesReplacesTheServer() throws IOException {
    var server = kubernetesDeployments().get("streamarr-server");
    var pod = server.at("/spec/template/spec");

    assertThat(environment(server))
        .containsEntry("IMAGE_STORAGE_PATH", "/data/artwork")
        .containsEntry("SUBTITLE_STORAGE_PATH", "/data/subtitles");

    var mount =
        pod.at("/containers/0/volumeMounts").values().stream()
            .filter(candidate -> "/data".equals(candidate.path("mountPath").asString()))
            .findFirst()
            .orElseThrow();
    assertThat(mount.path("readOnly").asBoolean(false)).isFalse();

    var volume =
        pod.path("volumes").values().stream()
            .filter(candidate -> candidate.path("name").equals(mount.required("name")))
            .findFirst()
            .orElseThrow();
    var claim = volume.path("persistentVolumeClaim");
    assertThat(claim.path("claimName").asString()).isEqualTo("streamarr-data");
    assertThat(claim.path("readOnly").asBoolean(false)).isFalse();
  }

  @Test
  @DisplayName(
      "Should mount the token signing key at the server's config tree when Kubernetes starts the"
          + " server")
  void shouldMountTokenSigningKeyAtServersConfigTreeWhenKubernetesStartsServer()
      throws IOException {
    var pod = kubernetesDeployments().get("streamarr-server").at("/spec/template/spec");
    var configTree = importedConfigTree();

    var mount =
        pod.at("/containers/0/volumeMounts").values().stream()
            .filter(candidate -> configTree.equals(Path.of(candidate.path("mountPath").asString())))
            .findFirst()
            .orElseThrow();
    var secret =
        pod.path("volumes").values().stream()
            .filter(candidate -> candidate.path("name").equals(mount.required("name")))
            .findFirst()
            .orElseThrow()
            .path("secret");

    var items = secret.path("items").values();
    var defaultMode = secret.path("defaultMode").asInt(Integer.parseInt("644", 8));
    assertThat(items.stream().map(item -> item.path("path").asString()))
        .containsExactly("AUTH_TOKEN_SIGNING_KEY");
    assertThat(items.stream().map(item -> item.path("mode").asInt(defaultMode)))
        .allSatisfy(
            mode -> assertThat(mode & Integer.parseInt("7", 8)).as("other users' access").isZero());
  }

  @Test
  @DisplayName(
      "Should delegate transport protection when Kubernetes workers connect through the Service")
  void shouldDelegateTransportProtectionWhenKubernetesWorkersConnectThroughService()
      throws IOException {
    var deployments = kubernetesDeployments();
    var server = environment(deployments.get("streamarr-server"));
    var worker = environment(deployments.get("streamarr-transcode-worker"));

    assertThat(server)
        .containsEntry("STREAMING_WORKER_SESSION_ADDRESS", "0.0.0.0")
        .containsEntry("STREAMING_WORKER_SESSION_PORT", "9090");
    assertThat(server.keySet()).noneMatch(name -> name.contains("TLS") || name.endsWith("ENABLED"));
    assertThat(worker)
        .containsEntry("TRANSCODE_WORKER_CONTROL_PLANE_HOST", "streamarr-server")
        .containsEntry("TRANSCODE_WORKER_CONTROL_PLANE_PORT", "9090");
    assertThat(worker.keySet())
        .noneMatch(name -> name.contains("TLS") || name.contains("PLAINTEXT"));
  }

  @Test
  @DisplayName("Should leave each official process on its image's UTF-8 locale when deployed")
  void shouldLeaveEachOfficialProcessOnItsImagesUtf8LocaleWhenDeployed() throws IOException {
    var composeServices =
        new ObjectMapper()
            .valueToTree(new Yaml().load(Files.readString(Path.of("docker-compose.yml"))))
            .path("services");
    var kubernetes = kubernetesDeployments();
    var environments =
        Map.of(
            "Compose streamarr-server",
            composeEnvironment(composeServices.path("streamarr-server")),
            "Compose transcode-worker",
            composeEnvironment(composeServices.path("transcode-worker")),
            "Kubernetes streamarr-server",
            environment(kubernetes.get("streamarr-server")),
            "Kubernetes streamarr-transcode-worker",
            environment(kubernetes.get("streamarr-transcode-worker")));

    assertSoftly(
        softly ->
            environments.forEach(
                (process, environment) ->
                    softly
                        .assertThat(environment.keySet())
                        .as(process)
                        .doesNotContain("LC_ALL", "LC_CTYPE", "LANG")));
  }

  private Map<String, String> composeEnvironment(JsonNode service) {
    return service.path("environment").properties().stream()
        .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().asString()));
  }

  private Path importedConfigTree() throws IOException {
    var application =
        new ObjectMapper()
            .valueToTree(
                new Yaml().load(Files.readString(Path.of("src/main/resources/application.yml"))));
    var location = application.at("/spring/config/import").asString();
    return Path.of(location.substring("optional:configtree:".length()));
  }

  private Map<String, JsonNode> kubernetesDeployments() throws IOException {
    var documents =
        new Yaml()
            .loadAll(Files.readString(Path.of("deploy/kubernetes/distributed-transcoding.yaml")));
    var mapper = new ObjectMapper();
    return StreamSupport.stream(documents.spliterator(), false)
        .<JsonNode>map(mapper::valueToTree)
        .filter(document -> "Deployment".equals(document.path("kind").asString()))
        .collect(
            Collectors.toMap(
                document -> document.path("metadata").path("name").asString(),
                document -> document));
  }

  private Map<String, String> environment(JsonNode deployment) {
    var variables =
        deployment.path("spec").path("template").path("spec").path("containers").get(0).path("env");
    return StreamSupport.stream(variables.spliterator(), false)
        .collect(
            Collectors.toMap(
                variable -> variable.path("name").asString(),
                variable -> variable.path("value").asString()));
  }
}
