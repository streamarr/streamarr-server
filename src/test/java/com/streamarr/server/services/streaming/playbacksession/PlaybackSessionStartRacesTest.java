package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Phaser;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Nothing can stop a start inside its registration, so two threads leave a barrier together in many
 * rounds. Correct code passes every round, and a fault there fails some of them.
 */
@Tag("UnitTest")
@DisplayName("Playback Session Start Races Tests")
class PlaybackSessionStartRacesTest {

  private static final Duration BOUND = Duration.ofSeconds(30);

  @ParameterizedTest(name = "{0} and {1}")
  @CsvSource({
    "BY_THE_CLIENT, BY_THE_CLIENT",
    "BY_THE_CLIENT, BY_A_STREAM_REQUEST",
    "BY_A_STREAM_REQUEST, BY_A_STREAM_REQUEST"
  })
  @DisplayName("Should play one start and refuse the other when both take the same free ID at once")
  void shouldPlayOneStartAndRefuseTheOtherWhenBothTakeTheSameFreeIdAtOnce(
      PlaybackStart one, PlaybackStart other) throws Exception {
    var streams = new FakeCreatingStreamingService();
    var service = playbackServiceBuilder(streams).build();
    var ids = rounds(2_000, UUID::randomUUID);
    var played = new ConcurrentLinkedQueue<UUID>();

    raceInEach(
        ids,
        id -> addIf(one.startUnder(id, service, streams), id, played),
        id -> addIf(other.startUnder(id, service, streams), id, played));

    assertThat(played).as("IDs that a start got").doesNotHaveDuplicates().hasSameSizeAs(ids);
  }

  @Test
  @DisplayName("Should leave nothing behind when a restart and a shutdown come at the same time")
  void shouldLeaveNothingBehindWhenARestartAndAShutdownComeAtTheSameTime() throws Exception {
    var rounds = rounds(8_000, Restart::new);

    raceInEach(rounds, Restart::playOrRefuse, restart -> restart.service.closeAll());

    rounds.forEach(Restart::assertThatNothingIsLeft);
  }

  @Test
  @DisplayName("Should leave nothing behind when the client stops playback as it starts again")
  void shouldLeaveNothingBehindWhenTheClientStopsPlaybackAsItStartsAgain() throws Exception {
    var rounds = rounds(10_000, Restart::new);

    raceInEach(rounds, Restart::playOrRefuse, Restart::stopUntilItEnded);

    rounds.forEach(Restart::assertThatNothingIsLeft);
  }

  private static <T> List<T> rounds(int count, Supplier<T> round) {
    return Stream.generate(round).limit(count).toList();
  }

  private static <T> void raceInEach(List<T> rounds, Consumer<T> one, Consumer<T> other)
      throws Exception {
    var barrier = new Phaser(2);
    try (var first = BoundedTask.start(() -> runEach(rounds, one, barrier));
        var second = BoundedTask.start(() -> runEach(rounds, other, barrier))) {
      first.await(BOUND);
      second.await(BOUND);
    }
  }

  // A failure lets the other thread go on alone, so the test ends with the failure and not a wait.
  private static <T> void runEach(List<T> rounds, Consumer<T> action, Phaser barrier)
      throws InterruptedException {
    try {
      for (var round : rounds) {
        barrier.awaitAdvanceInterruptibly(barrier.arrive());
        action.accept(round);
      }
    } finally {
      barrier.forceTermination();
    }
  }

  private static void addIf(boolean plays, UUID id, ConcurrentLinkedQueue<UUID> played) {
    if (plays) {
      played.add(id);
    }
  }

  /** A stream request that starts a playback session again on a server of its own. */
  private static final class Restart {

    private final CapturingEventPublisher events = new CapturingEventPublisher();
    private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
    private final PlaybackSessionService service =
        playbackServiceBuilder(streams).eventPublisher(events).build();
    private final StreamSession session = defaultSessionBuilder().build();
    private final AuthenticatedIdentity viewer = identityFor(session.getAuthority());
    private volatile boolean ended;

    private void playOrRefuse() {
      try {
        service.startAgain(
            StartPlaybackSessionAgainCommand.builder()
                .playbackSessionId(session.getPlaybackSessionId())
                .identity(viewer)
                .streamSession(session)
                .build());
      } catch (StreamSessionStartsLaterException _) {
        // The shutdown came first.
      } finally {
        ended = true;
      }
    }

    private void stopUntilItEnded() {
      var stop = new PlaybackSessionRequest(session.getPlaybackSessionId(), viewer);
      while (!ended) {
        service.close(stop);
        Thread.yield();
      }

      service.close(stop);
    }

    // Only a leftover owner entry passes a timeline report on.
    private void assertThatNothingIsLeft() {
      assertThat(service.activity()).as("playback sessions left").isEmpty();
      assertThat(streams.getAllSessions()).as("stream sessions left").isEmpty();

      events.clear();
      service.onStreamSessionTimelineReported(
          new StreamSessionTimelineReportedEvent(session.getRegistration()));
      assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
          .as("changes announced through an owner entry left")
          .isEmpty();
    }
  }
}
