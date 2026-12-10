package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Format Failure History Tests")
class FormatFailureHistoryTest {
  private static final PlayingChoice AUTO = PlayingChoice.requested(VideoQuality.AUTO);
  private static final EncodeFormat PQ_10_BIT = new EncodeFormat(VideoRange.PQ, 10);

  private final FormatFailureHistory history = new FormatFailureHistory();

  @Test
  @DisplayName("Should count only the first format attempt when nothing has failed")
  void shouldCountOnlyTheFirstFormatAttemptWhenNothingHasFailed() {
    assertThat(history.formatAttemptsSpent()).isEqualTo(1);
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
    assertThat(history.excludedEncodeFormats()).isEmpty();
    assertThat(history.excludedHardwareEncodeCodecFamilies()).isEmpty();
    assertThat(history.streamsEndingEarly()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should hold every codec family to software encoders when the hardware encoders of several"
          + " codec families fail")
  void shouldHoldEveryCodecFamilyToSoftwareEncodersWhenSeveralHardwareEncodersFail() {
    history.addFailedHardwareEncoder("hevc");
    history.addFailedHardwareEncoder("av1");
    history.addFailedHardwareEncoder("hevc");

    assertThat(history.excludedHardwareEncodeCodecFamilies())
        .containsExactlyInAnyOrder("hevc", "av1");
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
    assertThat(history.excludedEncodeFormats()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude the codec family when an 8-bit SDR encode fails")
  void shouldExcludeTheCodecFamilyWhenAn8BitSdrEncodeFails() {
    history.addFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO);

    assertThat(history.excludedEncodeCodecFamilies()).containsExactly("hevc");
    assertThat(history.excludedEncodeFormats()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude only the format when an HDR encode fails")
  void shouldExcludeOnlyTheFormatWhenAnHdrEncodeFails() {
    history.addFailedFormatAttempt(failedEncode("hevc", PQ_10_BIT), AUTO);

    assertThat(history.excludedEncodeFormats()).containsExactly(PQ_10_BIT);
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude only the format when a 10-bit SDR encode fails")
  void shouldExcludeOnlyTheFormatWhenA10BitSdrEncodeFails() {
    history.addFailedFormatAttempt(failedEncode("av1", EncodeFormat.SDR_10_BIT), AUTO);

    assertThat(history.excludedEncodeFormats()).containsExactly(EncodeFormat.SDR_10_BIT);
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude no encode when a copy or direct play fails")
  void shouldExcludeNoEncodeWhenACopyOrDirectPlayFails() {
    history.addFailedFormatAttempt(failed(new FailedFormatAttempt.Copy()), AUTO);
    history.addFailedFormatAttempt(failed(new FailedFormatAttempt.DirectPlay()), AUTO);
    history.addFailedFormatAttempt(
        failed(new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase()), AUTO);

    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
    assertThat(history.excludedEncodeFormats()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep every exclusion when encodes fail in several codec families and formats")
  void shouldKeepEveryExclusionWhenEncodesFailInSeveralCodecFamiliesAndFormats() {
    history.addFailedFormatAttempt(failedEncode("hevc", PQ_10_BIT), AUTO);
    history.addFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO);
    history.addFailedFormatAttempt(failedEncode("h264", EncodeFormat.SDR_8_BIT), AUTO);
    history.addFailedFormatAttempt(failedEncode("av1", EncodeFormat.SDR_10_BIT), AUTO);

    assertThat(history.excludedEncodeCodecFamilies()).containsExactlyInAnyOrder("hevc", "h264");
    assertThat(history.excludedEncodeFormats())
        .containsExactlyInAnyOrder(PQ_10_BIT, EncodeFormat.SDR_10_BIT);
  }

  @Test
  @DisplayName("Should spend no format attempt when a format attempt fails")
  void shouldSpendNoFormatAttemptWhenAFormatAttemptFails() {
    history.addFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO);

    assertThat(history.formatAttemptsSpent()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should count each spent format attempt when format attempts are spent")
  void shouldCountEachSpentFormatAttemptWhenFormatAttemptsAreSpent() {
    history.spendFormatAttempt();
    history.spendFormatAttempt();

    assertThat(history.formatAttemptsSpent()).isEqualTo(3);
  }

  @Test
  @DisplayName("Should keep every stream that ends early when several failures name streams")
  void shouldKeepEveryStreamThatEndsEarlyWhenSeveralFailuresNameStreams() {
    history.addStreamsEndingEarly(Set.of(1, 2));
    history.addStreamsEndingEarly(Set.of(2, 4));

    assertThat(history.streamsEndingEarly()).containsExactlyInAnyOrder(1, 2, 4);
  }

  private static FailedFormatAttempt failedEncode(String codecFamily, EncodeFormat format) {
    return failed(new FailedFormatAttempt.Encode(codecFamily, format));
  }

  private static FailedFormatAttempt failed(FailedFormatAttempt.Output output) {
    return new FailedFormatAttempt(new PlaybackSessionFailure.OutputMismatch(), output);
  }
}
