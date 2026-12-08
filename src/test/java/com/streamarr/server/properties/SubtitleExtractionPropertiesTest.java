package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction properties")
class SubtitleExtractionPropertiesTest {

  @Test
  @DisplayName("Should run four extractions at once when no thread count is set")
  void shouldRunFourExtractionsAtOnceWhenNoThreadCountIsSet() {
    assertThat(new SubtitleExtractionProperties(null).schedulerThreads()).isEqualTo(4);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("Should refuse the settings when the thread count is not positive")
  void shouldRefuseTheSettingsWhenTheThreadCountIsNotPositive(int threads) {
    assertThatThrownBy(() -> new SubtitleExtractionProperties(threads))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
