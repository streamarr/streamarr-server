package com.streamarr.server.config.observability;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@Tag("UnitTest")
@DisplayName("Compose storage deployment tests")
class ComposeStorageDeploymentTest {

  @Test
  @DisplayName("Should keep the database when Compose replaces PostgreSQL")
  void shouldKeepTheDatabaseWhenComposeReplacesPostgres() {
    assertPersistentMount(ComposeFile.service("postgres"), "postgres-data", "/var/lib/postgresql");
  }

  @Test
  @DisplayName("Should keep artwork and subtitles when Compose replaces the server")
  void shouldKeepArtworkAndSubtitlesWhenComposeReplacesTheServer() {
    var server = ComposeFile.service("streamarr-server");
    var environment = server.path("environment");

    assertPersistentMount(server, "artwork", environment.path("IMAGE_STORAGE_PATH").asString());
    assertPersistentMount(
        server, "subtitles", environment.path("SUBTITLE_STORAGE_PATH").asString());
  }

  private static void assertPersistentMount(JsonNode service, String volume, String path) {
    assertThat(path).as("%s storage path", volume).startsWith("/");
    assertThat(service.path("volumes").values())
        .extracting(JsonNode::asString)
        .contains("${STREAMARR_DATA_PATH:+${STREAMARR_DATA_PATH}/}" + volume + ":" + path);
    assertThat(ComposeFile.volumes().has(volume)).as("volume %s declared", volume).isTrue();
  }
}
