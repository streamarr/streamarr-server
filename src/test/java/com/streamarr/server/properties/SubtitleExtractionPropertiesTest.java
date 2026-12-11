package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction properties")
class SubtitleExtractionPropertiesTest {

  @Test
  @DisplayName("Should run four extractions at once when no thread count is set")
  void shouldRunFourExtractionsAtOnceWhenNoThreadCountIsSet() {
    assertThat(SubtitleExtractionProperties.builder().build().schedulerThreads()).isEqualTo(4);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("Should refuse the settings when the thread count is not positive")
  void shouldRefuseTheSettingsWhenTheThreadCountIsNotPositive(int threads) {
    var settings = SubtitleExtractionProperties.builder().schedulerThreads(threads);

    assertThatThrownBy(settings::build).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("Should give an attempt six hours when no timeout is set")
  void shouldGiveAnAttemptSixHoursWhenNoTimeoutIsSet() {
    assertThat(SubtitleExtractionProperties.builder().build().timeout())
        .isEqualTo(Duration.ofHours(6));
  }

  @Test
  @DisplayName("Should limit a document to 32 MiB and a font to 64 MiB when no limit is set")
  void shouldLimitADocumentTo32MibAndAFontTo64MibWhenNoLimitIsSet() {
    var settings = SubtitleExtractionProperties.builder().build();

    assertThat(settings.documentLengthLimitBytes()).isEqualTo(32L * 1024 * 1024);
    assertThat(settings.fontLengthLimitBytes()).isEqualTo(64L * 1024 * 1024);
  }

  @Test
  @DisplayName("Should limit an ASS document to 128 MiB when no limit is set")
  void shouldLimitAnAssDocumentTo128MibWhenNoLimitIsSet() {
    var settings = SubtitleExtractionProperties.builder().build();

    assertThat(settings.assDocumentLengthLimitBytes()).isEqualTo(128L * 1024 * 1024);
  }

  @Test
  @DisplayName("Should limit a PGS document to 256 MiB when no limit is set")
  void shouldLimitAPgsDocumentTo256MibWhenNoLimitIsSet() {
    var settings = SubtitleExtractionProperties.builder().build();

    assertThat(settings.pgsDocumentLengthLimitBytes()).isEqualTo(256L * 1024 * 1024);
  }

  @Test
  @DisplayName("Should backfill missing extractions at startup when no setting is given")
  void shouldBackfillMissingExtractionsAtStartupWhenNoSettingIsGiven() {
    assertThat(SubtitleExtractionProperties.builder().build().backfillAtStartup()).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("settingsThatAreNotPositive")
  @DisplayName("Should refuse the settings when a timeout or length limit is not positive")
  void shouldRefuseTheSettingsWhenATimeoutOrLengthLimitIsNotPositive(
      SubtitleExtractionProperties.SubtitleExtractionPropertiesBuilder settings) {
    assertThatThrownBy(settings::build).isInstanceOf(IllegalArgumentException.class);
  }

  private static Stream<Arguments> settingsThatAreNotPositive() {
    return Stream.of(
        arguments(
            named(
                "a timeout of zero",
                SubtitleExtractionProperties.builder().timeout(Duration.ZERO))),
        arguments(
            named(
                "a negative timeout",
                SubtitleExtractionProperties.builder().timeout(Duration.ofSeconds(-1)))),
        arguments(
            named(
                "a document limit of zero",
                SubtitleExtractionProperties.builder().documentLengthLimitBytes(0L))),
        arguments(
            named(
                "an ASS document limit of zero",
                SubtitleExtractionProperties.builder().assDocumentLengthLimitBytes(0L))),
        arguments(
            named(
                "a font limit of zero",
                SubtitleExtractionProperties.builder().fontLengthLimitBytes(0L))),
        arguments(
            named(
                "a PGS document limit of zero",
                SubtitleExtractionProperties.builder().pgsDocumentLengthLimitBytes(0L))));
  }
}
