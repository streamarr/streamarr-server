package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Worker Session Subtitle Settings Tests")
class WorkerSessionSubtitleSettingsTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("limitsWithALengthLimitOfZero")
  @DisplayName(
      "Should refuse the limits when a document, ASS document, PGS document or font length limit"
          + " is zero")
  void shouldRefuseTheLimitsWhenADocumentAssDocumentPgsDocumentOrFontLengthLimitIsZero(
      SubtitleReportLimits.SubtitleReportLimitsBuilder limits) {
    assertThatIllegalArgumentException()
        .isThrownBy(limits::build)
        .withMessage("Subtitle report length limits must be positive");
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  @DisplayName(
      "Should refuse the worker session settings when the subtitle extraction timeout is not"
          + " positive")
  void shouldRefuseTheWorkerSessionSettingsWhenTheSubtitleExtractionTimeoutIsNotPositive(
      long seconds) {
    var configuration =
        WorkerSessionServerConfiguration.builder()
            .subtitleExtractionTimeout(Duration.ofSeconds(seconds));

    assertThatIllegalArgumentException()
        .isThrownBy(configuration::build)
        .withMessage("Worker subtitle extraction timeout must be positive");
  }

  private static Stream<Arguments> limitsWithALengthLimitOfZero() {
    return Stream.of(
        arguments(named("a document limit of zero", positiveLimits().documentLengthLimitBytes(0))),
        arguments(
            named(
                "an ASS document limit of zero", positiveLimits().assDocumentLengthLimitBytes(0))),
        arguments(
            named("a PGS document limit of zero", positiveLimits().pgsDocumentLengthLimitBytes(0))),
        arguments(named("a font limit of zero", positiveLimits().fontLengthLimitBytes(0))));
  }

  private static SubtitleReportLimits.SubtitleReportLimitsBuilder positiveLimits() {
    return SubtitleReportLimits.builder()
        .documentLengthLimitBytes(1)
        .assDocumentLengthLimitBytes(1)
        .pgsDocumentLengthLimitBytes(1)
        .fontLengthLimitBytes(1);
  }
}
