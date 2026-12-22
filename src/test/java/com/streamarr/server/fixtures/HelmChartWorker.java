package com.streamarr.server.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import org.springframework.util.unit.DataSize;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The memory limit and the environment that the Helm chart gives its transcode worker. */
public record HelmChartWorker(
    @NonNull DataSize memoryLimit, @NonNull Map<String, String> environment) {

  private static final Path TEMPLATE =
      Path.of("deploy/kubernetes/streamarr/templates/transcode-worker.yaml");

  // Kubernetes fills these variables from the pod. The template states no value for them.
  private static final Set<String> FILLED_BY_KUBERNETES =
      Set.of("CPU_REQUEST", "TRANSCODE_WORKER_ID");

  public static HelmChartWorker read() throws IOException {
    var container = workerContainer();
    var resources = container.path("resources");
    var memoryLimit = resources.path("limits").path("memory").asString();
    var cpuRequest = resources.path("requests").path("cpu").asString();
    assertThat(cpuRequest).as("the CPU request in %s, in whole CPUs", TEMPLATE).matches("\\d+");
    assertThat(memoryLimit).as("the memory limit in %s", TEMPLATE).endsWith("i");
    // DataSize counts in powers of 1024 and writes Kubernetes' 1Gi as 1GB.
    return new HelmChartWorker(
        DataSize.parse(memoryLimit.replace('i', 'B')), environment(container, cpuRequest));
  }

  // Kubernetes replaces $(CPU_REQUEST) in a value the same way.
  private static Map<String, String> environment(JsonNode container, String cpuRequest) {
    var environment = new HashMap<String, String>();
    for (var variable : container.path("env")) {
      var name = variable.path("name").asString();
      if (FILLED_BY_KUBERNETES.contains(name)) {
        continue;
      }

      assertThat(variable.path("value").isString())
          .as("%s has a literal value in %s", name, TEMPLATE)
          .isTrue();
      environment.put(
          name, variable.path("value").asString().replace("$(CPU_REQUEST)", cpuRequest));
    }

    // A variable that an included template sets leaves no entry here.
    assertThat(environment)
        .as("the variables with a literal value in %s", TEMPLATE)
        .containsKeys("TRANSCODE_WORKER_SLOTS", "JAVA_TOOL_OPTIONS");
    return environment;
  }

  // The lines with template actions set no resource and no variable. The others are plain YAML.
  private static JsonNode workerContainer() throws IOException {
    try (var lines = Files.lines(TEMPLATE)) {
      var manifest = lines.filter(line -> !line.contains("{{")).collect(Collectors.joining("\n"));
      JsonNode deployment = new ObjectMapper().valueToTree(new Yaml().load(manifest));
      return deployment.at("/spec/template/spec/containers/0");
    }
  }
}
