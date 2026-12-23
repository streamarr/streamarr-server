package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Track Switch During A Hanging Cleanup Tests")
class TrackSwitchDuringAHangingCleanupTest {

  private static final Duration BOUND = Duration.ofSeconds(2);
  // The probe fixture's length, so its keyframes let the video play as a copy.
  private static final Duration VIDEO_END = Duration.ofMinutes(120);
  private static final Duration LATE_AUDIO_END = Duration.ofMinutes(125);

  private final AudioSessionRig rig = new AudioSessionRig();
  private final StreamingService streams = rig.streamingService();
  // Runs once the switch's stream session has started, before its playback session takes it.
  private WhileTheSwitchIsOpen whileTheSwitchIsOpen = _ -> {};
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams)
          .streamUrlLimit(started -> {
            runWhileTheSwitchIsOpen(started);
            return true;
          })
          .build();
  private StartPlaybackSessionCommand start;
  private StreamSession earlier;

  @BeforeEach
  void playACopyOfAFileWithALateAudioTrack() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var file =
        sessionWith(
                english("aac", STEREO).isDefault(true).endTime(Optional.of(VIDEO_END)),
                english("aac", STEREO).endTime(Optional.of(LATE_AUDIO_END)))
            .videoEnd(Optional.of(VIDEO_END))
            .declaration(defaultDeclarationBuilder().build())
            .build();
    start =
        startPlaybackBuilder()
            .mediaFileId(rig.storeFile(file))
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .build();
    earlier = playingOf(acceptedPlayback(playback.start(start)));
  }

  @Test
  @DisplayName(
      "Should refuse the track switch and play the earlier track on when a sweep ended the switch's"
          + " stream session and the stop of its job attempt hangs")
  void shouldRefuseTheTrackSwitchAndPlayOnWhenASweepEndedItsStreamSessionAndTheStopHangs()
      throws Exception {
    try (var sweep = new HangingCleanup(rig.transcodeExecutor()::duringNextDestruction)) {
      whileTheSwitchIsOpen = started -> sweep.begin(() -> endBySweep(streams, playback, started));
      try (var trackSwitch = BoundedTask.start(this::switchToTheLateTrack)) {
        assertThat(trackSwitch.await(BOUND))
            .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
      }

      sweep.finish();
    }

    assertThat(streams.getAllSessions()).containsExactly(earlier);
    assertThat(playingOf(playback.access(request()).orElseThrow())).isSameAs(earlier);
  }

  @FunctionalInterface
  private interface WhileTheSwitchIsOpen {
    void run(StreamSession started) throws Exception;
  }

  private void runWhileTheSwitchIsOpen(StreamSession started) {
    try {
      whileTheSwitchIsOpen.run(started);
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  // The late track gets no audio rendition, so a switch to it starts another stream session beside
  // the copy that plays.
  private Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> switchToTheLateTrack() {
    return playback.switchAudioTrack(
        SwitchPlaybackAudioTrackCommand.builder()
            .playbackSessionId(start.playbackSessionId())
            .streamSessionId(earlier.getSessionId())
            .identity(start.identity())
            .audioTrackPosition(1)
            .position(Duration.ofSeconds(30))
            .build());
  }

  private PlaybackSessionRequest request() {
    return new PlaybackSessionRequest(start.playbackSessionId(), start.identity());
  }

  private static StreamSession playingOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }
}
