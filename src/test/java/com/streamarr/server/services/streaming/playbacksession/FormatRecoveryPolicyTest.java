package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Format Recovery Policy Tests")
class FormatRecoveryPolicyTest {
  private static final PlayingChoice HIGH_720P = PlayingChoice.requested(VideoQuality.HIGH_720P);
  private static final PlaybackSessionFailure CONTINUATION_REFUSED =
      new PlaybackSessionFailure.CreationRejected(
          new CreateStreamSessionRejection.NoEligibleVideoFormat());
  private static final PlaybackSessionFailure DECODE_ERROR =
      new PlaybackSessionFailure.FixedFormatFailed(PlaybackFormatFailure.DECODE_ERROR);

  private final FormatRecoveryPolicy policy = new FormatRecoveryPolicy(4);

  @Test
  @DisplayName("Should reject a missing playing choice when deciding the next format attempt")
  void shouldRejectAMissingPlayingChoiceWhenDecidingTheNextFormatAttempt() {
    var failed =
        new FailedFormatAttempt(
            new PlaybackSessionFailure.OutputMismatch(), new FailedFormatAttempt.Copy());

    assertThatNullPointerException().isThrownBy(() -> policy.after(null, failed, 1));
  }

  @Test
  @DisplayName("Should reject a missing failed attempt when deciding the next format attempt")
  void shouldRejectAMissingFailedAttemptWhenDecidingTheNextFormatAttempt() {
    var choice = PlayingChoice.requested(VideoQuality.HIGH_720P);

    assertThatNullPointerException().isThrownBy(() -> policy.after(choice, null, 1));
  }

  // ADR 0100: a refusal for lack of capacity ends playback in place of the spent budget.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresOfAutosLastFormatAttempt")
  @DisplayName(
      "Should end playback with the server's own failure in place of the spent budget when Auto's"
          + " last format attempt fails")
  void shouldEndPlaybackWithTheServersOwnFailureInPlaceOfTheSpentBudgetWhenAutosLastAttemptFails(
      PlaybackSessionFailure reason, PlaybackSessionFailure expected) {
    var failed =
        new FailedFormatAttempt(
            reason,
            new FailedFormatAttempt.Encode(
                "hevc", EncodeFormat.hdr(VideoRange.PQ), Optional.empty()));

    var next = policy.after(PlayingChoice.requested(VideoQuality.AUTO), failed, 4);

    assertThat(next).isEqualTo(new NextFormatAttempt.Fail(expected));
  }

  static Stream<Arguments> failuresOfAutosLastFormatAttempt() {
    var lackOfCapacity =
        new PlaybackSessionFailure.CreationRejected(
            new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    var noVideoFormat =
        new PlaybackSessionFailure.CreationRejected(
            new CreateStreamSessionRejection.NoEligibleVideoFormat());
    var startupFailed = new PlaybackSessionFailure.StartupFailed();
    var spentBudget = new PlaybackSessionFailure.AttemptsExhausted();
    return Stream.of(
        Arguments.of(Named.of("a refusal for lack of capacity", lackOfCapacity), lackOfCapacity),
        Arguments.of(Named.of("a failed start", startupFailed), startupFailed),
        Arguments.of(Named.of("a refusal without a video format", noVideoFormat), spentBudget),
        Arguments.of(
            Named.of("an output mismatch", new PlaybackSessionFailure.OutputMismatch()),
            spentBudget),
        Arguments.of(
            Named.of("an invalid specification", new PlaybackSessionFailure.InvalidSpecification()),
            spentBudget),
        Arguments.of(
            Named.of("a late first segment", new PlaybackSessionFailure.FirstSegmentOpenedLate()),
            spentBudget),
        Arguments.of(
            Named.of(
                "a failed Dolby Vision conversion",
                new PlaybackSessionFailure.DolbyVisionConversionFailed()),
            spentBudget),
        Arguments.of(
            Named.of(
                "a format error",
                new PlaybackSessionFailure.FixedFormatFailed(PlaybackFormatFailure.DECODE_ERROR)),
            spentBudget),
        Arguments.of(Named.of("a spent budget", spentBudget), spentBudget));
  }

  @Test
  @DisplayName(
      "Should clear the upload budget as the cause when a failed copy's format change replaces"
          + " HDR_NOT_KEPT")
  void shouldClearTheUploadBudgetAsTheCauseWhenAFailedCopysFormatChangeReplacesHdrNotKept() {
    var hdrNotKept =
        new PlayingChoice(
            VideoQuality.HIGH_720P,
            Optional.of(PlaybackFormatChange.HDR_NOT_KEPT),
            Optional.of(new UploadBudgetCause(40)));
    var failed = new FailedFormatAttempt(DECODE_ERROR, new FailedFormatAttempt.Copy());

    var next = policy.after(hdrNotKept, failed, 1);

    var copyFailed =
        new PlayingChoice(
            VideoQuality.HIGH_720P,
            Optional.of(PlaybackFormatChange.COPY_FAILED),
            Optional.empty());
    assertThat(next).isEqualTo(NextFormatAttempt.Another.encoding(copyFailed));
  }

  // ADR 0100: only a PQ or HLG encode that software could not continue encodes again in a fixed
  // quality. A 10-bit SDR encode, or an encode that the player rejected, ends playback.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failedEncodesOfAFixedQuality")
  @DisplayName(
      "Should encode a fixed quality again only when software cannot continue its HDR encode")
  void shouldEncodeAFixedQualityAgainOnlyWhenSoftwareCannotContinueItsHdrEncode(
      FailedFormatAttempt failed, NextFormatAttempt expected) {
    var next = policy.after(HIGH_720P, failed, 1);

    assertThat(next).isEqualTo(expected);
  }

  static Stream<Arguments> failedEncodesOfAFixedQuality() {
    var encodeAgain = NextFormatAttempt.Another.encoding(HIGH_720P);
    return Stream.of(
        Arguments.of(
            Named.of(
                "a refused continuation of a PQ encode",
                continuationRefused(EncodeFormat.hdr(VideoRange.PQ))),
            encodeAgain),
        Arguments.of(
            Named.of(
                "a refused continuation of an HLG encode",
                continuationRefused(EncodeFormat.hdr(VideoRange.HLG))),
            encodeAgain),
        Arguments.of(
            Named.of(
                "a refused continuation of a 10-bit SDR encode",
                continuationRefused(EncodeFormat.SDR_10_BIT)),
            new NextFormatAttempt.Fail(CONTINUATION_REFUSED)),
        Arguments.of(
            Named.of(
                "a continuation of an HLG encode that failed to start",
                continuationFailedToStart(EncodeFormat.hdr(VideoRange.HLG))),
            encodeAgain),
        Arguments.of(
            Named.of(
                "a continuation of a 10-bit SDR encode that failed to start",
                continuationFailedToStart(EncodeFormat.SDR_10_BIT)),
            new NextFormatAttempt.Fail(new PlaybackSessionFailure.StartupFailed())),
        Arguments.of(
            Named.of(
                "a PQ encode that the player rejected",
                new FailedFormatAttempt(
                    DECODE_ERROR,
                    new FailedFormatAttempt.Encode(
                        "av1", EncodeFormat.hdr(VideoRange.PQ), Optional.empty()))),
            new NextFormatAttempt.Fail(DECODE_ERROR)));
  }

  @Test
  @DisplayName(
      "Should end a fixed quality's playback for its spent budget when the software continuation of"
          + " its PQ encode is refused")
  void shouldEndAFixedQualitysPlaybackForItsSpentBudgetWhenItsPqContinuationIsRefused() {
    var failed = continuationRefused(EncodeFormat.hdr(VideoRange.PQ));

    var next = policy.after(HIGH_720P, failed, 4);

    assertThat(next)
        .isEqualTo(new NextFormatAttempt.Fail(new PlaybackSessionFailure.AttemptsExhausted()));
  }

  private static FailedFormatAttempt continuationRefused(EncodeFormat format) {
    return new FailedFormatAttempt(CONTINUATION_REFUSED, withoutSoftwareContinuation(format));
  }

  private static FailedFormatAttempt continuationFailedToStart(EncodeFormat format) {
    return new FailedFormatAttempt(
        new PlaybackSessionFailure.StartupFailed(), withoutSoftwareContinuation(format));
  }

  private static FailedFormatAttempt.EncodeWithoutSoftwareContinuation withoutSoftwareContinuation(
      EncodeFormat format) {
    return new FailedFormatAttempt.EncodeWithoutSoftwareContinuation(
        new FailedFormatAttempt.Encode("av1", format, Optional.empty()));
  }
}
