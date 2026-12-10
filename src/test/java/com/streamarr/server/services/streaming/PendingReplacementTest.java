package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.VideoQuality;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Pending Replacement Tests")
class PendingReplacementTest {

  private final UUID replacedId = UUID.randomUUID();
  private final PendingReplacement pending =
      PendingReplacement.builder()
          .planned(
              FormatAttemptPlanner.planTheFirstFormatAttempt(
                  UUID.randomUUID(), VideoQuality.ORIGINAL))
          .replacedId(replacedId)
          .replacedOutput(new FailedFormatAttempt.Copy())
          .track(
              new ChosenTrack.Subtitle(
                  new SubtitleTrackChoice.AtPosition(0), Duration.ofSeconds(95)))
          .failure(Optional.empty())
          .heldBackFailure(Optional.empty())
          .build();

  @Test
  @DisplayName("Should hold back the failure of the replaced stream session when none is held")
  void shouldHoldBackTheFailureOfTheReplacedStreamSessionWhenNoneIsHeld() {
    var invalidSpecification = invalidSpecificationOf(replacedId);

    var holding = pending.holdingBack(invalidSpecification);

    assertThat(holding.heldBackFailure()).contains(invalidSpecification);
  }

  @Test
  @DisplayName(
      "Should keep the first failure of the replaced stream session when the stream session fails"
          + " again")
  void shouldKeepTheFirstFailureOfTheReplacedStreamSessionWhenTheStreamSessionFailsAgain() {
    var invalidSpecification = invalidSpecificationOf(replacedId);
    var failedCopy =
        new StreamSessionFailure.CopyFailed(
            replacedId, new PlaybackSessionFailure.OutputMismatch());

    var holding = pending.holdingBack(invalidSpecification).holdingBack(failedCopy);

    assertThat(holding.heldBackFailure()).contains(invalidSpecification);
  }

  private static StreamSessionFailure invalidSpecificationOf(UUID streamSessionId) {
    return new StreamSessionFailure.TranscodeFailedTerminally(
        streamSessionId, new PlaybackSessionFailure.InvalidSpecification());
  }
}
