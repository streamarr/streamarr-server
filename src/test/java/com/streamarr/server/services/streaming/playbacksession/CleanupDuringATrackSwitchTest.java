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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Cleanup During A Track Switch Tests")
class CleanupDuringATrackSwitchTest {

  private static final Duration BOUND = Duration.ofSeconds(2);
  private static final String VARIANT = StreamSession.defaultVariant();
  // The probe fixture's length, so its keyframes let the video play as a copy.
  private static final Duration VIDEO_END = Duration.ofMinutes(120);
  private static final Duration LATE_AUDIO_END = Duration.ofMinutes(125);

  private final AudioSessionRig rig = new AudioSessionRig();
  private final StreamingService streams = rig.streamingService();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  // Runs once the switch's stream session has started, before its playback session takes it.
  private WhileTheSwitchIsOpen whileTheSwitchIsOpen = _ -> {};
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams)
          .streamUrlLimit(started -> {
            runWhileTheSwitchIsOpen(started);
            return true;
          })
          .eventPublisher(events)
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
    try (var sweep = new HangingCleanup(rig.transcodeExecutor()::duringNextStreamSessionEnd)) {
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

  @ParameterizedTest(name = "{0}")
  @EnumSource(End.class)
  @DisplayName(
      "Should end both stream sessions and their held requests when the playback session ends"
          + " during a track switch and the stop of a job attempt hangs")
  void shouldEndBothStreamSessionsWhenThePlaybackSessionEndsDuringATrackSwitchAndAStopHangs(
      End end) {
    try (var cleanup = new HangingCleanup(rig.transcodeExecutor()::duringNextStreamSessionEnd)) {
      whileTheSwitchIsOpen =
          started -> {
            try (var ofTheEarlier = heldRequestOf(earlier);
                var ofTheStarted = heldRequestOf(started)) {
              cleanup.begin(() -> end.of(this));

              assertThat(streams.getAllSessions()).isEmpty();
              assertThat(List.of(ofTheEarlier.await(BOUND), ofTheStarted.await(BOUND)))
                  .containsOnly(new SegmentDelivery.SessionEnded());
              cleanup.finish();
            }
          };

      assertThat(switchToTheLateTrack())
          .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(End.class)
  @DisplayName(
      "Should stop both job attempts when the playback session ends during a track switch and the"
          + " deletion of the segments hangs")
  void shouldStopBothJobAttemptsWhenThePlaybackSessionEndsDuringATrackSwitchAndTheDeletionHangs(
      End end) {
    try (var cleanup = new HangingCleanup(rig.segmentStore()::duringNextDeletion)) {
      whileTheSwitchIsOpen =
          _ -> {
            assertThat(rig.transcodeExecutor().getRunningCount()).isEqualTo(2);
            cleanup.begin(() -> end.of(this));

            assertThat(rig.transcodeExecutor().getRunningCount()).isZero();
            assertThat(streams.getAllSessions()).isEmpty();
            cleanup.finish();
          };

      assertThat(switchToTheLateTrack())
          .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(End.class)
  @DisplayName(
      "Should end both stream sessions when the playback session ends during a track switch and a"
          + " listener of the change ends in an Error")
  void
      shouldEndBothStreamSessionsWhenThePlaybackSessionEndsDuringATrackSwitchAndAListenerEndsInAnError(
          End end) {
    var failure = new StackOverflowError("A listener of the change recurses");
    whileTheSwitchIsOpen =
        _ -> {
          events.whilePublishing(_ -> {
            throw failure;
          });
          assertThatThrownBy(() -> end.of(this)).isSameAs(failure);
          events.whilePublishing(_ -> {});

          assertThat(rig.transcodeExecutor().getRunningCount()).isZero();
          assertThat(streams.getAllSessions()).isEmpty();
        };

    assertThat(switchToTheLateTrack())
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
  }

  @Test
  @DisplayName(
      "Should count the unserved segments of both stream sessions as removed for the disk when a"
          + " short disk ends the playback session during a track switch")
  void
      shouldCountBothStreamSessionsForTheDiskWhenAShortDiskEndsThePlaybackSessionDuringATrackSwitch() {
    whileTheSwitchIsOpen =
        started -> {
          rig.storeUnservedSegment(earlier);
          rig.storeUnservedSegment(started);
          endForAShortDisk(earlier);
        };

    assertThat(switchToTheLateTrack())
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));

    assertThat(rig.unservedSegmentsCountedAs("disk_pressure_eviction")).isEqualTo(2);
    assertThat(rig.unservedSegmentsCountedAs("session_ended")).isZero();
  }

  private void endForAShortDisk(StreamSession session) {
    var registration = session.getRegistration();
    streams.evictSessionIfLastAccessedBefore(
        registration, Instant.MAX, playback.closeOf(registration));
  }

  @RequiredArgsConstructor
  private enum End {
    CLIENT_STOP((test, _) -> test.playback.close(test.request())),
    SWEEP((test, playing) -> endBySweep(test.streams, test.playback, playing));

    private final BiConsumer<CleanupDuringATrackSwitchTest, StreamSession> end;

    private void of(CleanupDuringATrackSwitchTest test) {
      end.accept(test, test.earlier);
    }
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
            .streamSessionId(earlier.getStreamSessionId())
            .identity(start.identity())
            .audioTrackPosition(1)
            .position(Duration.ofSeconds(30))
            .build());
  }

  // The job attempt stores nothing, so the request waits for its segment.
  private BoundedTask<SegmentDelivery> heldRequestOf(StreamSession session) {
    var registration = session.getRegistration();
    var request =
        BoundedTask.start(() -> rig.coordinator().deliver(registration, VARIANT, "segment1.m4s"));
    var held = rig.transcodeExecutor().heldSegmentRequests();
    await().atMost(BOUND).until(() -> held.holdsRequestsOn(registration, VARIANT));
    return request;
  }

  private PlaybackSessionRequest request() {
    return new PlaybackSessionRequest(start.playbackSessionId(), start.identity());
  }

  private static StreamSession playingOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }
}
