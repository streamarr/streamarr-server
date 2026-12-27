package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Format Failure History Tests")
class FormatFailureHistoryTest {
  private static final PlayingChoice AUTO = PlayingChoice.requested(VideoQuality.AUTO);
  private static final PlayingChoice ORIGINAL = PlayingChoice.requested(VideoQuality.ORIGINAL);
  private static final PlayingChoice HIGH_720P = PlayingChoice.requested(VideoQuality.HIGH_720P);
  private static final PlaybackSessionFailure CLIENT_DECODE_ERROR =
      new PlaybackSessionFailure.FixedFormatFailed(PlaybackFormatFailure.DECODE_ERROR);
  private static final FailedFormatAttempt.Output DOLBY_VISION_COPY =
      new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
  private static final EncodeFormat PQ_10_BIT = new EncodeFormat(VideoRange.PQ, 10);

  private FormatFailureHistory history = FormatFailureHistory.none();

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
    history = history.withFailedHardwareEncoder("hevc");
    history = history.withFailedHardwareEncoder("av1");
    history = history.withFailedHardwareEncoder("hevc");

    assertThat(history.excludedHardwareEncodeCodecFamilies())
        .containsExactlyInAnyOrder("hevc", "av1");
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
    assertThat(history.excludedEncodeFormats()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude the codec family when an 8-bit SDR encode fails")
  void shouldExcludeTheCodecFamilyWhenAn8BitSdrEncodeFails() {
    history = history.withFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO);

    assertThat(history.excludedEncodeCodecFamilies()).containsExactly("hevc");
    assertThat(history.excludedEncodeFormats()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude only the format when an HDR encode fails")
  void shouldExcludeOnlyTheFormatWhenAnHdrEncodeFails() {
    history = history.withFailedFormatAttempt(failedEncode("hevc", PQ_10_BIT), AUTO);

    assertThat(history.excludedEncodeFormats()).containsExactly(PQ_10_BIT);
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude only the format when a 10-bit SDR encode fails")
  void shouldExcludeOnlyTheFormatWhenA10BitSdrEncodeFails() {
    history = history.withFailedFormatAttempt(failedEncode("av1", EncodeFormat.SDR_10_BIT), AUTO);

    assertThat(history.excludedEncodeFormats()).containsExactly(EncodeFormat.SDR_10_BIT);
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should exclude only the format when the software continuation of an HDR encode is refused")
  void shouldExcludeOnlyTheFormatWhenTheSoftwareContinuationOfAnHdrEncodeIsRefused() {
    var withoutContinuation =
        new FailedFormatAttempt.EncodeWithoutSoftwareContinuation(
            new FailedFormatAttempt.Encode("av1", PQ_10_BIT, Optional.empty()));

    history = history.withFailedFormatAttempt(failed(withoutContinuation), AUTO);

    assertThat(history.excludedEncodeFormats()).containsExactly(PQ_10_BIT);
    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude no encode when a copy or direct play fails")
  void shouldExcludeNoEncodeWhenACopyOrDirectPlayFails() {
    history = history.withFailedFormatAttempt(failed(new FailedFormatAttempt.Copy()), AUTO);
    history = history.withFailedFormatAttempt(failed(new FailedFormatAttempt.DirectPlay()), AUTO);
    history =
        history.withFailedFormatAttempt(
            failed(new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase()), AUTO);

    assertThat(history.excludedEncodeCodecFamilies()).isEmpty();
    assertThat(history.excludedEncodeFormats()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep every exclusion when encodes fail in several codec families and formats")
  void shouldKeepEveryExclusionWhenEncodesFailInSeveralCodecFamiliesAndFormats() {
    history = history.withFailedFormatAttempt(failedEncode("hevc", PQ_10_BIT), AUTO);
    history = history.withFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO);
    history = history.withFailedFormatAttempt(failedEncode("h264", EncodeFormat.SDR_8_BIT), AUTO);
    history = history.withFailedFormatAttempt(failedEncode("av1", EncodeFormat.SDR_10_BIT), AUTO);

    assertThat(history.excludedEncodeCodecFamilies()).containsExactlyInAnyOrder("hevc", "h264");
    assertThat(history.excludedEncodeFormats())
        .containsExactlyInAnyOrder(PQ_10_BIT, EncodeFormat.SDR_10_BIT);
  }

  @Test
  @DisplayName("Should spend no format attempt when a format attempt fails")
  void shouldSpendNoFormatAttemptWhenAFormatAttemptFails() {
    history = history.withFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO);

    assertThat(history.formatAttemptsSpent()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should count each spent format attempt when format attempts are spent")
  void shouldCountEachSpentFormatAttemptWhenFormatAttemptsAreSpent() {
    history = history.withASpentFormatAttempt();
    history = history.withASpentFormatAttempt();

    assertThat(history.formatAttemptsSpent()).isEqualTo(3);
  }

  @Test
  @DisplayName("Should refuse to give back a format attempt when only the first one is spent")
  void shouldRefuseToGiveBackAFormatAttemptWhenOnlyTheFirstOneIsSpent() {
    assertThatThrownBy(history::withAFormatAttemptGivenBack)
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("Should keep every stream that ends early when several failures name streams")
  void shouldKeepEveryStreamThatEndsEarlyWhenSeveralFailuresNameStreams() {
    history = history.withStreamsEndingEarly(Set.of(1, 2));
    history = history.withStreamsEndingEarly(Set.of(2, 4));

    assertThat(history.streamsEndingEarly()).containsExactlyInAnyOrder(1, 2, 4);
  }

  // The planner can hold a history while a later failure arrives.
  @Test
  @DisplayName("Should leave the earlier history as it was when later failures follow it")
  void shouldLeaveTheEarlierHistoryAsItWasWhenLaterFailuresFollowIt() {
    var earlier =
        FormatFailureHistory.none()
            .withFailedFormatAttempt(failedEncode("hevc", EncodeFormat.SDR_8_BIT), AUTO)
            .withFailedHardwareEncoder("hevc")
            .withStreamsEndingEarly(Set.of(1));

    var later =
        earlier
            .withFailedFormatAttempt(failedEncode("h264", EncodeFormat.SDR_8_BIT), AUTO)
            .withFailedHardwareEncoder("h264")
            .withStreamsEndingEarly(Set.of(2))
            .withASpentFormatAttempt();

    assertThat(earlier.excludedEncodeCodecFamilies()).containsExactly("hevc");
    assertThat(earlier.excludedHardwareEncodeCodecFamilies()).containsExactly("hevc");
    assertThat(earlier.streamsEndingEarly()).containsExactly(1);
    assertThat(earlier.formatAttemptsSpent()).isEqualTo(1);
    assertThat(later.excludedEncodeCodecFamilies()).containsExactlyInAnyOrder("hevc", "h264");
    assertThat(later.excludedHardwareEncodeCodecFamilies())
        .containsExactlyInAnyOrder("hevc", "h264");
    assertThat(later.streamsEndingEarly()).containsExactlyInAnyOrder(1, 2);
    assertThat(later.formatAttemptsSpent()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should allow direct play, a copy or an encode when nothing has failed")
  void shouldAllowDirectPlayACopyOrAnEncodeWhenNothingHasFailed() {
    assertThat(history.videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE);
  }

  @Test
  @DisplayName("Should allow a copy or an encode when direct play fails on Original")
  void shouldAllowACopyOrAnEncodeWhenDirectPlayFailsOnOriginal() {
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(CLIENT_DECODE_ERROR, new FailedFormatAttempt.DirectPlay()),
            ORIGINAL);

    assertThat(history.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
  }

  @Test
  @DisplayName("Should allow only an encode when a copy fails")
  void shouldAllowOnlyAnEncodeWhenACopyFails() {
    history = history.withFailedFormatAttempt(failed(new FailedFormatAttempt.Copy()), ORIGINAL);

    assertThat(history.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresThatTheStrippedCopyAvoids")
  @DisplayName(
      "Should allow the copy with Dolby Vision stripped or an encode when the client or the"
          + " conversion fails the Dolby Vision copy")
  void shouldAllowTheStrippedCopyOrAnEncodeWhenTheClientOrTheConversionFailsTheDolbyVisionCopy(
      PlaybackSessionFailure reason) {
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(reason, DOLBY_VISION_COPY), ORIGINAL);

    assertThat(history.videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
  }

  static Stream<PlaybackSessionFailure> failuresThatTheStrippedCopyAvoids() {
    return Stream.of(CLIENT_DECODE_ERROR, new PlaybackSessionFailure.DolbyVisionConversionFailed());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresThatTheStrippedCopyRepeats")
  @DisplayName(
      "Should allow only an encode when the Dolby Vision copy fails in a way that the stripped"
          + " copy repeats")
  void shouldAllowOnlyAnEncodeWhenTheDolbyVisionCopyFailsInAWayThatTheStrippedCopyRepeats(
      PlaybackSessionFailure reason) {
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(reason, DOLBY_VISION_COPY), ORIGINAL);

    assertThat(history.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  static Stream<PlaybackSessionFailure> failuresThatTheStrippedCopyRepeats() {
    return Stream.of(
        new PlaybackSessionFailure.OutputMismatch(),
        new PlaybackSessionFailure.InvalidSpecification(),
        new PlaybackSessionFailure.FirstSegmentOpenedLate());
  }

  @Test
  @DisplayName(
      "Should allow only an encode when the stripped copy fails after the Dolby Vision copy")
  void shouldAllowOnlyAnEncodeWhenTheStrippedCopyFailsAfterTheDolbyVisionCopy() {
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(CLIENT_DECODE_ERROR, DOLBY_VISION_COPY), ORIGINAL);
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(CLIENT_DECODE_ERROR, new FailedFormatAttempt.Copy()), ORIGINAL);

    assertThat(history.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  @Test
  @DisplayName(
      "Should keep allowing only an encode when the Dolby Vision copy's failure arrives after a"
          + " copy failed")
  void shouldKeepAllowingOnlyAnEncodeWhenTheDolbyVisionCopysFailureArrivesAfterACopyFailed() {
    history = history.withFailedFormatAttempt(failed(new FailedFormatAttempt.Copy()), ORIGINAL);
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(CLIENT_DECODE_ERROR, DOLBY_VISION_COPY), ORIGINAL);

    assertThat(history.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  @Test
  @DisplayName(
      "Should allow the stripped copy when the Dolby Vision copy fails after direct play failed")
  void shouldAllowTheStrippedCopyWhenTheDolbyVisionCopyFailsAfterDirectPlayFailed() {
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(CLIENT_DECODE_ERROR, new FailedFormatAttempt.DirectPlay()),
            ORIGINAL);
    history =
        history.withFailedFormatAttempt(
            new FailedFormatAttempt(CLIENT_DECODE_ERROR, DOLBY_VISION_COPY), ORIGINAL);

    assertThat(history.videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
  }

  @Test
  @DisplayName("Should allow only an encode when an encode fails in Auto")
  void shouldAllowOnlyAnEncodeWhenAnEncodeFailsInAuto() {
    history = history.withFailedFormatAttempt(failedEncode("h264", EncodeFormat.SDR_8_BIT), AUTO);

    assertThat(history.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
  }

  @Test
  @DisplayName(
      "Should keep letting the copy play over the upload budget when another format attempt fails"
          + " after the encode that replaced it")
  void shouldKeepLettingTheCopyPlayOverTheUploadBudgetWhenAnotherFormatAttemptFailsLater() {
    var replacedACopy =
        new FailedFormatAttempt.Encode(
            "av1", EncodeFormat.SDR_8_BIT, Optional.of(new UploadBudgetCause(11)));
    history = history.withFailedFormatAttempt(failed(replacedACopy), AUTO);

    history = history.withFailedFormatAttempt(failedEncode("h264", EncodeFormat.SDR_8_BIT), AUTO);

    assertThat(history.copyPlaysOverTheUploadBudget()).isTrue();
  }

  // A fixed quality's failed encode ends playback, so no format attempt follows it to narrow.
  @Test
  @DisplayName("Should rule out no video output when an encode fails in a fixed quality")
  void shouldRuleOutNoVideoOutputWhenAnEncodeFailsInAFixedQuality() {
    history =
        history.withFailedFormatAttempt(failedEncode("h264", EncodeFormat.SDR_8_BIT), HIGH_720P);

    assertThat(history.videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE);
  }

  private static FailedFormatAttempt failedEncode(String codecFamily, EncodeFormat format) {
    return failed(new FailedFormatAttempt.Encode(codecFamily, format, Optional.empty()));
  }

  private static FailedFormatAttempt failed(FailedFormatAttempt.Output output) {
    return new FailedFormatAttempt(new PlaybackSessionFailure.OutputMismatch(), output);
  }
}
