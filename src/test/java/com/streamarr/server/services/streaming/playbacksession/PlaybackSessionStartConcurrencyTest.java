package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Playback Session Start Concurrency Tests")
class PlaybackSessionStartConcurrencyTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService(registry);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams).eventPublisher(events).build();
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

  @Test
  @DisplayName(
      "Should start another playback session at once when a start waits for the end of the one that"
          + " holds its ID")
  void shouldStartAnotherOneAtOnceWhenAStartWaitsForTheEndOfTheOneThatHoldsItsId()
      throws Exception {
    var start = startPlaybackBuilder().build();
    service.start(start);
    var ending = streams.getAllSessions().iterator().next();

    try (var end = endThatHoldsThePlaybackSessionOf(ending);
        var sameId = BoundedTask.start(() -> service.start(start))) {
      await().atMost(BOUND).until(sameId::isWaiting);

      try (var another = BoundedTask.start(() -> service.start(startPlaybackBuilder().build()))) {
        assertThat(another.await(BOUND)).isInstanceOf(Outcome.Accepted.class);
      }

      end.finish();
      assertThat(sameId.await(BOUND)).isInstanceOf(Outcome.Accepted.class);
    }
  }

  // Both found the playback session that holds the ID, and each removes it once it closed. The
  // later removal must leave the start that took the ID.
  @ParameterizedTest(name = "{0} and {1}")
  @CsvSource({
    "BY_THE_CLIENT, BY_THE_CLIENT",
    "BY_THE_CLIENT, BY_A_STREAM_REQUEST",
    "BY_A_STREAM_REQUEST, BY_A_STREAM_REQUEST"
  })
  @DisplayName(
      "Should play one start and refuse the other when both wait for the end of the playback"
          + " session that holds their ID")
  void shouldPlayOneStartAndRefuseTheOtherWhenBothWaitForTheEndOfTheOneThatHoldsTheirId(
      PlaybackStart one, PlaybackStart other) throws Exception {
    var earlier = startPlaybackBuilder().build();
    service.start(earlier);
    var id = earlier.playbackSessionId();
    var ending = streams.getAllSessions().iterator().next();

    try (var end = endThatHoldsThePlaybackSessionOf(ending);
        var first = BoundedTask.start(() -> one.startUnder(id, service, streams));
        var second = BoundedTask.start(() -> other.startUnder(id, service, streams))) {
      await().atMost(BOUND).until(() -> first.isWaiting() && second.isWaiting());
      end.finish();

      assertThat(List.of(first.await(BOUND), second.await(BOUND)))
          .containsExactlyInAnyOrder(true, false);
    }

    assertThat(streams.getAllSessions())
        .singleElement()
        .satisfies(playing ->
            assertThat(service.activity(id))
                .map(PlaybackSessionActivity::currentFormatAttempt)
                .contains(new PlaybackFormatAttempt.Ready(playing)));
  }

  // Both close before the first cleanup, so the second one is closed and still holds its ID when
  // the first one's end is announced.
  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should take the place of a closed playback session with the same ID when its cleanup has yet"
          + " to begin")
  void shouldTakeThePlaceOfAClosedPlaybackSessionWhenItsCleanupHasYetToBegin(PlaybackStart start) {
    var one = startPlaybackBuilder().build();
    var other = startPlaybackBuilder().mediaFileId(one.mediaFileId()).build();
    service.start(one);
    service.start(other);
    var restarted = new AtomicReference<UUID>();
    var plays = new AtomicBoolean();
    events.whilePublishing(event -> {
      events.whilePublishing(_ -> {});
      restarted.set(
          event.equals(new PlaybackSessionChangedEvent(one.playbackSessionId()))
              ? other.playbackSessionId()
              : one.playbackSessionId());
      plays.set(start.startUnder(restarted.get(), service, streams));
    });

    service.closeMediaFiles(Set.of(one.mediaFileId()));

    assertThat(plays).isTrue();
    assertThat(service.activity())
        .extracting(PlaybackSessionActivity::playbackSessionId)
        .containsExactly(restarted.get());
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getPlaybackSessionId)
        .containsExactly(restarted.get());
  }

  // The sweep ends the stream session and closes the playback session in one step, so whatever asks
  // that playback session anything waits until the test lets the step go on.
  private HangingCleanup endThatHoldsThePlaybackSessionOf(StreamSession session) {
    return HangingCleanup.of(
        registry::afterNextConditionalRemoval, () -> endBySweep(streams, service, session));
  }

  private static SwitchPlaybackAudioTrackCommand switchToTheSecondTrackOf(StreamSession playing) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(playing.getPlaybackSessionId())
        .streamSessionId(playing.getStreamSessionId())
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
