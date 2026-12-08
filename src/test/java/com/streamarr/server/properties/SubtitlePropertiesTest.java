package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Subtitle properties")
class SubtitlePropertiesTest {

  @Test
  @DisplayName("Should use the given storage path when one is configured")
  void shouldUseTheGivenStoragePathWhenOneIsConfigured() {
    var properties = new SubtitleProperties("/srv/streamarr/subtitles");

    assertThat(properties.storagePath()).isEqualTo("/srv/streamarr/subtitles");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "  "})
  @DisplayName("Should use a folder in the temporary folder when no storage path is configured")
  void shouldUseAFolderInTheTemporaryFolderWhenNoStoragePathIsConfigured(String configured) {
    var properties = new SubtitleProperties(configured);

    assertThat(properties.storagePath())
        .isEqualTo(Path.of(System.getProperty("java.io.tmpdir"), "streamarr-subtitles").toString());
  }
}
