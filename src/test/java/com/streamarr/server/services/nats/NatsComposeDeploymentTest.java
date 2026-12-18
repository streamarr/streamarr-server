package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.config.observability.ComposeFile;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@Tag("UnitTest")
@DisplayName("Compose NATS deployment tests")
class NatsComposeDeploymentTest {

  private static final String STORE_DIRECTORY_FLAG = "--store_dir=";
  private static final String NATS_VOLUME = "nats-data";

  @Test
  @DisplayName("Should point the server at the Compose NATS service when Compose starts the server")
  void shouldPointTheServerAtTheComposeNatsServiceWhenComposeStartsTheServer() {
    var url =
        ComposeFile.service("streamarr-server").path("environment").path("NATS_URL").asString();

    assertThat(URI.create(url).getHost()).isEqualTo("nats");
    assertThat(ComposeFile.service("nats").isMissingNode()).as("the nats service").isFalse();
  }

  @Test
  @DisplayName("Should publish no NATS port on the host when Compose starts NATS")
  void shouldPublishNoNatsPortOnTheHostWhenComposeStartsNats() {
    assertThat(ComposeFile.service("nats").has("ports")).isFalse();
  }

  @Test
  @DisplayName("Should keep JetStream data in a named volume when the data path variable is unset")
  void shouldKeepJetStreamDataInANamedVolumeWhenTheDataPathVariableIsUnset() {
    var command = ComposeFile.service("nats").path("command").values().stream();

    assertThat(command.map(JsonNode::asString)).contains("--jetstream");
    assertThat(natsMounts(Map.of())).contains(NATS_VOLUME + ":" + storeDirectory());
    assertThat(ComposeFile.volumes().has(NATS_VOLUME))
        .as("top-level declaration of the %s volume", NATS_VOLUME)
        .isTrue();
  }

  @Test
  @DisplayName("Should keep JetStream data under the data path when the data path variable is set")
  void shouldKeepJetStreamDataUnderTheDataPathWhenTheDataPathVariableIsSet() {
    var variables = Map.of("STREAMARR_DATA_PATH", "/srv/streamarr");

    assertThat(natsMounts(variables))
        .contains("/srv/streamarr/" + NATS_VOLUME + ":" + storeDirectory());
  }

  private static String storeDirectory() {
    return ComposeFile.service("nats").path("command").values().stream()
        .map(JsonNode::asString)
        .filter(argument -> argument.startsWith(STORE_DIRECTORY_FLAG))
        .map(argument -> argument.substring(STORE_DIRECTORY_FLAG.length()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("NATS names no JetStream store directory"));
  }

  private static List<String> natsMounts(Map<String, String> variables) {
    return ComposeFile.service("nats").path("volumes").values().stream()
        .map(mount -> ComposeFile.withVariables(mount.asString(), variables))
        .toList();
  }
}
