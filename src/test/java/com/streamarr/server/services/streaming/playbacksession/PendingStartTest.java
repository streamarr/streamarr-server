package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Pending Start Tests")
class PendingStartTest {
  // ADR 0100: a failed continuation fails the encode that it continued, and only the counted format
  // attempt after that failure can end playback with the continuation's failure.
  @ParameterizedTest(name = "{0}")
  @MethodSource("startsThatRecoverFromNoFailedEncode")
  @DisplayName(
      "Should refuse the failure of a software continuation when the start is no counted recovery"
          + " from a failed encode")
  void shouldRefuseAFailedContinuationWhenTheStartIsNoCountedRecoveryFromAFailedEncode(
      PendingStart start) {
    var failure = new PlaybackSessionFailure.StartupFailed();

    assertThatThrownBy(() -> start.afterTheFailedContinuation(failure))
        .isInstanceOf(IllegalArgumentException.class);
  }

  static Stream<Named<PendingStart>> startsThatRecoverFromNoFailedEncode() {
    return Stream.of(
        Named.of("no format attempt follows", PendingStart.none()),
        Named.of(
            "the software continuation itself",
            PendingStart.none()
                .followedBy(
                    planned(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT),
                    Optional.of(DecisionReason.HARDWARE_ENCODER_FAILED))),
        Named.of(
            "a counted recovery from a failed copy",
            PendingStart.none()
                .followedBy(
                    planned(BudgetUse.SPENDS_A_FORMAT_ATTEMPT),
                    Optional.of(DecisionReason.COPY_FAILED))),
        Named.of(
            "a recovery from a failed encode that spends no format attempt",
            PendingStart.none()
                .followedBy(
                    planned(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT),
                    Optional.of(DecisionReason.ENCODE_FAILED))));
  }

  private static PlannedStreamSession planned(BudgetUse budgetUse) {
    return PlannedStreamSession.builder()
        .registration(StreamSessionRegistration.forNewStreamSession())
        .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(PlayingChoice.requested(VideoQuality.AUTO))
        .playsWhenEncoding(PlayingChoice.requested(VideoQuality.AUTO))
        .budgetUse(budgetUse)
        .build();
  }
}
