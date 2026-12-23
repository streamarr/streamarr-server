package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Playback Session Start Concurrency Tests")
class PlaybackSessionStartConcurrencyTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PausingOwners owners = new PausingOwners();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams).eventPublisher(events).streamOwners(owners).build();
  private final CountDownLatch workersAsked = new CountDownLatch(1);
  private final CountDownLatch workersAnswer = new CountDownLatch(1);

  @Test
  @DisplayName(
      "Should refuse the identifier in use and start another playback session at once when a track"
          + " switch of the first one waits for the workers")
  void shouldRefuseTheIdInUseAndStartAnotherOneAtOnceWhenATrackSwitchWaitsForTheWorkers()
      throws Exception {
    streams.shapeSessions(PlaybackSessionStartConcurrencyTest::withASecondAudioTrackThatEndsEarly);
    var start = startPlaybackBuilder().build();
    service.start(start);
    var playing = streams.getAllSessions().iterator().next();
    streams.duringNextCopiedAudioEnd(this::waitForTheWorkers);

    try (var switching =
        BoundedTask.start(() -> service.switchAudioTrack(switchToTheSecondTrackOf(playing)))) {
      awaitWithinBound(workersAsked);

      try (var sameId = BoundedTask.start(() -> service.start(start));
          var another = BoundedTask.start(() -> service.start(startPlaybackBuilder().build()))) {
        assertThat(sameId.await(BOUND))
            .isEqualTo(
                Outcome.rejected(new StartPlaybackSessionRejection.PlaybackSessionIdInUse()));
        assertThat(another.await(BOUND)).isInstanceOf(Outcome.Accepted.class);
      } finally {
        workersAnswer.countDown();
      }

      assertThat(switching.await(BOUND)).isInstanceOf(Outcome.Accepted.class);
    }
  }

  // An owner entry that comes after a close stays for good. So a client must not be able to stop
  // the playback session before the service adds the entry.
  @Test
  @DisplayName(
      "Should announce nothing for an ended stream session when a client stop came just before the"
          + " service knew its playback session")
  void shouldAnnounceNothingForAnEndedStreamSessionWhenAClientStopCameJustBeforeItsOwnerWasKnown() {
    var start = startAgainOf(defaultPlaybackAuthorityBuilder().build());
    var stop = new PlaybackSessionRequest(start.playbackSessionId(), start.identity());
    owners.beforeNextEntry(() -> service.close(stop));

    service.startAgain(start);
    service.close(stop);
    events.clear();
    service.onStreamSessionTimelineReported(
        new StreamSessionTimelineReportedEvent(start.streamSession().getRegistration()));

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  private static final class PausingOwners extends StreamSessionOwners {

    private Runnable beforeNextEntry = () -> {};

    private void beforeNextEntry(Runnable callback) {
      beforeNextEntry = callback;
    }

    @Override
    void add(StreamSessionRegistration registration, PlaybackSession owner) {
      var callback = beforeNextEntry;
      beforeNextEntry = () -> {};
      callback.run();
      super.add(registration, owner);
    }
  }

  private static StartPlaybackSessionAgainCommand startAgainOf(PlaybackAuthority authority) {
    var playbackSessionId = UUID.randomUUID();
    return StartPlaybackSessionAgainCommand.builder()
        .playbackSessionId(playbackSessionId)
        .identity(identityFor(authority))
        .streamSession(
            defaultSessionBuilder()
                .playbackSessionId(playbackSessionId)
                .authority(authority)
                .build())
        .build();
  }

  private static SwitchPlaybackAudioTrackCommand switchToTheSecondTrackOf(StreamSession playing) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(playing.getPlaybackSessionId())
        .streamSessionId(playing.getSessionId())
        .identity(identityFor(playing.getAuthority()))
        .audioTrackPosition(1)
        .position(Duration.ofSeconds(30))
        .build();
  }

  // Beyond the end that the probe states for the track, only a worker's copy knows where it ends.
  private static StreamSession.StreamSessionBuilder withASecondAudioTrackThatEndsEarly(
      StreamSession.StreamSessionBuilder session) {
    var first = audioStreamBuilder("aac").index(1).build();
    var second =
        audioStreamBuilder("aac").index(2).endTime(Optional.of(Duration.ofSeconds(20))).build();
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(
                List.of(new AudioRendition(1, remuxDecisionBuilder().build().audioDecision())))
            .replacementAudioTrackStreamIndexes(List.of(2))
            .build();
    return session
        .mediaProbe(defaultProbeBuilder().streams(List.of(first, second)).build())
        .transcodeDecision(remuxDecisionBuilder().audioDelivery(renditions).build());
  }

  private void waitForTheWorkers() {
    workersAsked.countDown();
    awaitWithinBound(workersAnswer);
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(3 * BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the race point", interrupted);
    }
  }
}
