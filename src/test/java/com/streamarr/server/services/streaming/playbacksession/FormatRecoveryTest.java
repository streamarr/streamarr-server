package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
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
}
