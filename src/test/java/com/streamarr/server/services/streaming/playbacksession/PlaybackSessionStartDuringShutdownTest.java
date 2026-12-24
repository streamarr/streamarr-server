package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The shutdown marks the service as closed, and then closes one playback session after another. */
@Tag("UnitTest")
@DisplayName("Playback Session Start During Shutdown Tests")
class PlaybackSessionStartDuringShutdownTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  // The map returns these IDs in this order, so the shutdown closes the first one first.
  private static final UUID FIRST_ID = new UUID(0, 0);
  private static final UUID SECOND_ID = new UUID(0, 1);

  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService(registry);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams).eventPublisher(events).build();

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should refuse a start and leave nothing behind when the shutdown already closed every"
          + " playback session")
  void shouldRefuseAStartAndLeaveNothingBehindWhenTheShutdownAlreadyClosedEveryPlaybackSession(
      PlaybackStart start) {
    playUnder(FIRST_ID);
    events.clear();
    var answer = new AtomicReference<Throwable>();
    streams.beforeNextEnd(() -> answer.set(answerTo(start, SECOND_ID)));

    service.closeAll();

    assertThat(answer).hasValueSatisfying(refusal -> assertThatItNamesTheShutdown(refusal, start));
    assertThatNothingIsLeft();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(FIRST_ID));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should refuse a start and leave nothing behind when the shutdown has yet to look for the"
          + " started playback session")
  void shouldRefuseAStartAndLeaveNothingBehindWhenTheShutdownHasYetToLookForIt(PlaybackStart start)
      throws Exception {
    var first = playUnder(FIRST_ID);
    events.clear();

    try (var end = endThatHoldsThePlaybackSessionOf(first);
        var shutdown = BoundedTask.start(service::closeAll)) {
      await().atMost(BOUND).until(shutdown::isWaiting);

      assertThatItNamesTheShutdown(answerTo(start, SECOND_ID), start);

      assertThat(streams.getAllSessions()).isEmpty();
      end.finish();
      shutdown.await(BOUND);
    }

    assertThatNothingIsLeft();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(FIRST_ID));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should name the shutdown and not the ID in use when the shutdown has yet to close the"
          + " playback session with that ID")
  void shouldNameTheShutdownWhenItHasYetToCloseThePlaybackSessionWithThatId(PlaybackStart start)
      throws Exception {
    var first = playUnder(FIRST_ID);
    playUnder(SECOND_ID);

    try (var end = endThatHoldsThePlaybackSessionOf(first);
        var shutdown = BoundedTask.start(service::closeAll)) {
      await().atMost(BOUND).until(shutdown::isWaiting);
      assertThat(service.activity(SECOND_ID)).isPresent();

      assertThatItNamesTheShutdown(answerTo(start, SECOND_ID), start);

      end.finish();
      shutdown.await(BOUND);
    }

    assertThatNothingIsLeft();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should refuse a start at once and publish nothing for it when the shutdown already began and"
          + " the playback session with that ID cannot answer")
  void shouldRefuseAStartAtOnceWhenTheShutdownAlreadyBeganAndTheHolderOfItsIdCannotAnswer(
      PlaybackStart start) throws Exception {
    var holder = playUnder(FIRST_ID);
    events.clear();

    try (var end = endThatHoldsThePlaybackSessionOf(holder);
        var shutdown = BoundedTask.start(service::closeAll)) {
      await().atMost(BOUND).until(shutdown::isWaiting);

      try (var starting = BoundedTask.start(() -> answerTo(start, FIRST_ID))) {
        assertThatItNamesTheShutdown(starting.await(BOUND), start);
      }

      end.finish();
      shutdown.await(BOUND);
    }

    assertThatNothingIsLeft();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(FIRST_ID));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should refuse a start and leave nothing behind when the shutdown begins while the start"
          + " waits for the end of the playback session that holds its ID")
  void shouldRefuseAStartAndLeaveNothingBehindWhenTheShutdownBeginsWhileTheStartWaitsForItsId(
      PlaybackStart start) throws Exception {
    var ending = endThatHoldsThePlaybackSessionOf(playUnder(FIRST_ID));

    var answer = answerToAStartThatAsksTheHolderAsTheShutdownBegins(start, ending);

    assertThatItNamesTheShutdown(answer, start);
    assertThatNothingIsLeft();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should name the shutdown and not the ID in use when the shutdown begins while the start asks"
          + " the playback session that keeps its ID")
  void shouldNameTheShutdownWhenItBeginsWhileTheStartAsksThePlaybackSessionThatKeepsItsId(
      PlaybackStart start) throws Exception {
    var sweep = sweepThatHoldsAndKeepsThePlaybackSessionOf(playUnder(FIRST_ID));

    var answer = answerToAStartThatAsksTheHolderAsTheShutdownBegins(start, sweep);

    assertThatItNamesTheShutdown(answer, start);
    assertThatNothingIsLeft();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackStart.class)
  @DisplayName(
      "Should refuse a start and leave nothing behind when the shutdown begins as the start ends"
          + " and has yet to close the started playback session")
  void shouldRefuseAStartAndLeaveNothingBehindWhenTheShutdownBeginsAsTheStartEnds(
      PlaybackStart start) throws Exception {
    var first = playUnder(FIRST_ID);

    try (var end = endThatHoldsThePlaybackSessionOf(first)) {
      var shutdown = shutdownThatBeginsAtTheNextChange();

      assertThatItNamesTheShutdown(answerTo(start, SECOND_ID), start);

      assertThat(service.activity(SECOND_ID)).isPresent();
      end.finish();
      shutdown.get().await(BOUND);
    }

    assertThatNothingIsLeft();
  }

  // The streaming service throws this when a stream session ends before its first job starts.
  @Test
  @DisplayName(
      "Should name the shutdown when it ends the client's stream session before the first job"
          + " starts")
  void shouldNameTheShutdownWhenItEndsTheClientsStreamSessionBeforeTheFirstJobStarts() {
    var ended = new SessionNotFoundException(UUID.randomUUID());
    streams.whileNextSessionStarts(() -> {
      service.closeAll();
      throw ended;
    });

    assertThat(answerTo(PlaybackStart.BY_THE_CLIENT, FIRST_ID))
        .isInstanceOf(PlaybackSessionClosedException.class)
        .hasCause(ended);
    assertThatNothingIsLeft();
  }

  @Test
  @DisplayName(
      "Should name the shutdown and not the lack of capacity when the workers leave during the"
          + " client's start")
  void shouldNameTheShutdownAndNotTheLackOfCapacityWhenTheWorkersLeaveDuringTheClientsStart() {
    streams.shapeSessions(session -> {
      service.closeAll();
      return session;
    });
    streams.rejectNextCreation(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());

    assertThat(answerTo(PlaybackStart.BY_THE_CLIENT, FIRST_ID))
        .isInstanceOf(PlaybackSessionClosedException.class);
    assertThatNothingIsLeft();
  }

  private StreamSession playUnder(UUID playbackSessionId) {
    service.start(startPlaybackBuilder().playbackSessionId(playbackSessionId).build());
    return streams.getAllSessions().stream()
        .filter(session -> session.getPlaybackSessionId().equals(playbackSessionId))
        .findFirst()
        .orElseThrow();
  }

  // The start asks first, so it gets its answer before the shutdown closes the holder.
  private Throwable answerToAStartThatAsksTheHolderAsTheShutdownBegins(
      PlaybackStart start, HangingCleanup stepThatHoldsTheHolder) throws Exception {
    try (stepThatHoldsTheHolder;
        var starting = BoundedTask.start(() -> answerTo(start, FIRST_ID))) {
      await().atMost(BOUND).until(starting::isWaiting);

      try (var shutdown = BoundedTask.start(service::closeAll)) {
        await().atMost(BOUND).until(shutdown::isWaiting);
        stepThatHoldsTheHolder.finish();
        shutdown.await(BOUND);
      }

      return starting.await(BOUND);
    }
  }

  // The sweep ends the stream session and closes the playback session in one step, so whatever asks
  // that playback session anything waits until the test lets the step go on.
  private HangingCleanup endThatHoldsThePlaybackSessionOf(StreamSession session) {
    return HangingCleanup.of(
        registry::afterNextConditionalRemoval, () -> endBySweep(streams, service, session));
  }

  // No access is as old as the cutoff, so the sweep ends nothing.
  private HangingCleanup sweepThatHoldsAndKeepsThePlaybackSessionOf(StreamSession session) {
    var registration = session.getRegistration();
    return HangingCleanup.of(
        registry::beforeNextRemoval,
        () ->
            streams.endSessionIfLastAccessedBefore(
                registration, Instant.MIN, service.closeOf(registration)));
  }

  // A start announces its change last. The shutdown then marks the service as closed, and waits for
  // the first playback session that it closes.
  private AtomicReference<BoundedTask<?>> shutdownThatBeginsAtTheNextChange() {
    var shutdown = new AtomicReference<BoundedTask<?>>();
    events.whilePublishing(_ -> {
      events.whilePublishing(_ -> {});
      shutdown.set(BoundedTask.start(service::closeAll));
      await().atMost(BOUND).until(shutdown.get()::isWaiting);
    });
    return shutdown;
  }

  private Throwable answerTo(PlaybackStart start, UUID playbackSessionId) {
    return catchThrowable(() -> start.startUnder(playbackSessionId, service, streams));
  }

  private static void assertThatItNamesTheShutdown(Throwable answer, PlaybackStart start) {
    assertThat(answer)
        .isInstanceOf(
            switch (start) {
              case BY_THE_CLIENT -> PlaybackSessionClosedException.class;
              case BY_A_STREAM_REQUEST -> StreamSessionStartsLaterException.class;
            });
  }

  private void assertThatNothingIsLeft() {
    assertThat(service.activity()).isEmpty();
    assertThat(service.holds(FIRST_ID)).isFalse();
    assertThat(service.holds(SECOND_ID)).isFalse();
    assertThat(streams.getAllSessions()).isEmpty();
  }
}
