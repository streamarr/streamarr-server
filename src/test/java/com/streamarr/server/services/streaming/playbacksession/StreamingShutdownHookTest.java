package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.UnservedSegmentsFixture.unservedSegments;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Streaming Shutdown Hook Tests")
class StreamingShutdownHookTest {

  @Test
  @DisplayName("Should finish child cleanup when closing logical playback throws")
  void shouldFinishChildCleanupWhenClosingLogicalPlaybackThrows() {
    var streams = new FakeCreatingStreamingService();
    var playback = playbackServiceBuilder(streams).build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    streams.addSession(StreamSessionFixture.buildActiveSession());
    streams.failNextDestroy(initial.currentFormatAttempt().streamSessionId());
    var hook = new StreamingShutdownHook(streams, playback, unservedSegments());

    assertThatNoException().isThrownBy(hook::onShutdown);

    assertThat(playback.access(playbackRequest(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should discard queued replacement when shutdown finds no child stream")
  void shouldDiscardQueuedReplacementWhenShutdownFindsNoChildStream() {
    var streams = new FakeCreatingStreamingService();
    var work = new ArrayDeque<Runnable>();
    var playback = playbackServiceBuilder(streams).executor(work::add).build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    var childId = initial.currentFormatAttempt().streamSessionId();
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(reg(childId), UUID.randomUUID(), "default"));
    streams.destroySession(childId);
    assertThat(
            playback.access(playbackRequest(initial, command)).orElseThrow().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(streams.getAllSessions()).isEmpty();

    new StreamingShutdownHook(streams, playback, unservedSegments()).onShutdown();
    work.forEach(Runnable::run);

    assertThat(playback.access(playbackRequest(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start no stream session when queued recoveries run during the first cleanup of a"
          + " shutdown")
  void shouldStartNoStreamSessionWhenQueuedRecoveriesRunDuringTheFirstCleanupOfAShutdown() {
    var streams = new FakeCreatingStreamingService();
    var recoveries = new ArrayDeque<Runnable>();
    var playback = playbackServiceBuilder(streams).executor(recoveries::add).build();
    queueARecovery(playback);
    queueARecovery(playback);
    var openDuringTheFirstCleanup = new ArrayList<Integer>();
    var startedByARecovery = new AtomicBoolean();
    streams.whileNextSessionStarts(() -> startedByARecovery.set(true));
    streams.beforeNextDestroy(() -> {
      openDuringTheFirstCleanup.add(playback.activity().size());
      recoveries.forEach(Runnable::run);
    });

    new StreamingShutdownHook(streams, playback, unservedSegments()).onShutdown();

    assertThat(startedByARecovery).isFalse();
    assertThat(openDuringTheFirstCleanup).containsExactly(0);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep each playback session ID until its own stream session ends when a shutdown"
          + " closes two playback sessions")
  void shouldKeepEachPlaybackSessionIdUntilItsOwnStreamSessionEndsWhenAShutdownClosesTwo() {
    var streams = new FakeCreatingStreamingService();
    var playback = playbackServiceBuilder(streams).build();
    var ids =
        List.of(
            acceptedPlayback(playback.start(startPlaybackBuilder().build())).playbackSessionId(),
            acceptedPlayback(playback.start(startPlaybackBuilder().build())).playbackSessionId());
    var heldAtEachCleanup = new ArrayList<Set<UUID>>();
    var stillStreamingAtEachCleanup = new ArrayList<Set<UUID>>();
    Runnable recordBoth =
        () -> {
          heldAtEachCleanup.add(ids.stream().filter(playback::holds).collect(toSet()));
          stillStreamingAtEachCleanup.add(
              streams.getAllSessions().stream()
                  .map(StreamSession::getPlaybackSessionId)
                  .collect(toSet()));
        };
    streams.beforeNextDestroy(() -> {
      recordBoth.run();
      streams.beforeNextDestroy(recordBoth);
    });

    new StreamingShutdownHook(streams, playback, unservedSegments()).onShutdown();

    assertThat(stillStreamingAtEachCleanup).extracting(Set::size).containsExactly(2, 1);
    assertThat(heldAtEachCleanup).isEqualTo(stillStreamingAtEachCleanup);
    assertThat(ids).noneMatch(playback::holds);
  }

  private static void queueARecovery(PlaybackSessionService playback) {
    var initial = acceptedPlayback(playback.start(startPlaybackBuilder().build()));
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            reg(initial.currentFormatAttempt().streamSessionId()), UUID.randomUUID(), "default"));
  }

  @Test
  @DisplayName("Should destroy all active sessions when shutdown hook fires")
  void shouldDestroyAllActiveSessionsWhenShutdownHookFires() {
    var service = new FakeStreamingService();
    var session1 = StreamSessionFixture.buildActiveSession();
    var session2 = StreamSessionFixture.buildActiveSession();
    service.addSession(session1);
    service.addSession(session2);

    var hook =
        new StreamingShutdownHook(
            service, playbackServiceBuilder(service).build(), unservedSegments());
    hook.onShutdown();

    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(service.getDestroyedIds())
        .containsExactlyInAnyOrder(session1.getSessionId(), session2.getSessionId());
  }

  @Test
  @DisplayName("Should not throw when no active sessions exist during shutdown")
  void shouldNotThrowWhenNoActiveSessionsExistDuringShutdown() {
    var service = new FakeStreamingService();

    var hook =
        new StreamingShutdownHook(
            service, playbackServiceBuilder(service).build(), unservedSegments());
    hook.onShutdown();

    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(service.getDestroyedIds()).isEmpty();
  }
}
