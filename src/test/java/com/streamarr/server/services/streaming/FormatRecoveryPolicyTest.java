package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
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
            reason, new FailedFormatAttempt.Encode("hevc", EncodeFormat.hdr(VideoRange.PQ)));

    var next = policy.after(PlayingChoice.requested(VideoQuality.AUTO), failed, 4);

    assertThat(next).isEqualTo(new NextFormatAttempt.Fail(expected));
  }

  static Stream<Arguments> failuresOfAutosLastFormatAttempt() {
    var lackOfCapacity =
        new PlaybackSessionFailure.CreationRejected(
            new CreateStreamSessionRejection.TranscodeCapacityUnavailable(3));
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
}
