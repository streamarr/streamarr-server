package com.streamarr.server.services.subtitle;

import static com.streamarr.server.jooq.generated.tables.ServerSettings.SERVER_SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.properties.SubtitleProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Subtitle document store in the application")
class SubtitleDocumentStoreIT extends AbstractIntegrationTest {

  @Autowired private SubtitleDocumentStore store;
  @Autowired private SubtitleProperties properties;
  @Autowired private DSLContext dsl;

  private final SubtitleAttemptFolder attempt =
      new SubtitleAttemptFolder(UUID.randomUUID(), UUID.randomUUID());

  @AfterEach
  void tearDown() {
    store.deleteAttempt(attempt);
  }

  @Test
  @DisplayName(
      "Should write an attempt's files under the settings row's id when the application stores"
          + " them")
  void shouldWriteAnAttemptsFilesUnderTheSettingsRowsIdWhenTheApplicationStoresThem()
      throws IOException {
    try (var document = store.create(attempt, new SubtitleAttemptFile.WebVttDocument(0))) {
      document.write("WEBVTT\n".getBytes(StandardCharsets.UTF_8));
    }

    var settingsRowId = dsl.select(SERVER_SETTINGS.ID).from(SERVER_SETTINGS).fetchSingle().value1();
    assertThat(
            Path.of(properties.storagePath())
                .resolve(settingsRowId.toString())
                .resolve(attempt.mediaFileId().toString())
                .resolve(attempt.attemptId().toString())
                .resolve("track-0.vtt"))
        .isRegularFile();
  }
}
