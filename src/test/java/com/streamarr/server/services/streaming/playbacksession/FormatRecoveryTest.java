package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Format Recovery Tests")
class FormatRecoveryTest {

  @Test
  @DisplayName("Should exclude the failed encode when a terminal failure ends playback")
  void shouldExcludeTheFailedEncodeWhenATerminalFailureEndsPlayback() {
    var encode =
        defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264")).build().facts();
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(encode.registration(), VideoQuality.AUTO);
    var reason = new PlaybackSessionFailure.InvalidSpecification();
    var recovery = FormatRecovery.beforeAnyFailure(new FormatRecoveryPolicy(3));

    var outcome =
        recovery.after(
            new StreamSessionFailure.TranscodeFailedTerminally(encode.registration(), reason),
            CurrentFormatAttempt.Ready.playing(encode, planned),
            Optional.empty(),
            StreamSessionRegistration.forNewStreamSession());

    assertThat(outcome)
        .isInstanceOfSatisfying(
            FormatRecovery.PlaybackEnds.class, ends -> assertThat(ends.reason()).isEqualTo(reason));
    assertThat(outcome.learned().history().excludedEncodeCodecFamilies()).containsExactly("h264");
  }

  // The streaming service holds a stream session before the playback session adopts it.
  @Test
  @DisplayName(
      "Should let the copy follow without another format attempt when a worker fails the encode that"
          + " replaced it before the playback session adopts that encode")
  void shouldLetTheCopyFollowWhenTheEncodeThatReplacedItFailsBeforeItsAdoption() {
    var failed = StreamSessionRegistration.forNewStreamSession();
    var planned = FormatAttemptPlanner.planTheFirstFormatAttempt(failed, VideoQuality.AUTO);
    var recovery = FormatRecovery.beforeAnyFailure(new FormatRecoveryPolicy(1));

    var outcome =
        recovery.after(
            new StreamSessionFailure.TranscodeFailedTerminally(
                failed, new PlaybackSessionFailure.OutputMismatch()),
            CurrentFormatAttempt.Pending.of(planned, Optional.empty()),
            Optional.of(
                new FailedFormatAttempt.Encode(
                    "av1", EncodeFormat.SDR_8_BIT, Optional.of(new UploadBudgetCause(11)))),
            StreamSessionRegistration.forNewStreamSession());

    assertThat(outcome)
        .isInstanceOfSatisfying(
            FormatRecovery.CopyAlone.class,
            copy -> assertThat(copy.next().planned().spendsAFormatAttempt()).isFalse());
    var history = outcome.learned().history();
    assertThat(history.videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE);
    assertThat(history.copyPlaysOverTheUploadBudget()).isTrue();
    assertThat(history.formatAttemptsSpent()).isEqualTo(1);
    assertThat(history.excludedEncodeCodecFamilies()).containsExactly("av1");
  }
}
