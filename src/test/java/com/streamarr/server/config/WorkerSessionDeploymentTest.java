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
  @DisplayName("Should leave each Compose process on its image's UTF-8 locale when deployed")
  void shouldLeaveEachComposeProcessOnItsImagesUtf8LocaleWhenDeployed() throws IOException {
    var composeServices =
        new ObjectMapper()
            .valueToTree(new Yaml().load(Files.readString(Path.of("docker-compose.yml"))))
            .path("services");
    var environments =
        Map.of(
            "Compose streamarr-server",
            composeEnvironment(composeServices.path("streamarr-server")),
            "Compose transcode-worker",
            composeEnvironment(composeServices.path("transcode-worker")));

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
}
