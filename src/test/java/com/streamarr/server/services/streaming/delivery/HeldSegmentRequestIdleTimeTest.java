package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.keyframesAt;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.playbacksession.SessionReaper;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Held Segment Request Idle Time Tests")
class HeldSegmentRequestIdleTimeTest {

  private static final Duration TIME_BEFORE_FIRST_SWEEP = Duration.ofSeconds(10);
  private static final Duration TIME_BETWEEN_SWEEPS = Duration.ofSeconds(15);
  private static final Duration BOUND = Duration.ofSeconds(5);

  // Starts at the wall clock, which a resumed variant stamps on its stream session.
  private final MutableClock clock = new MutableClock(new AtomicReference<>(Instant.now()));
  private final FakeTranscodeExecutor worker = new FakeTranscodeExecutor();
  private StreamSession session;
  private ProducerLifecycleService lifecycle;
  private SegmentDeliveryCoordinator coordinator;
  private SessionReaper reaper;
  private Instant nextCheck;

  private static Stream<Arguments> sessionTimeoutsThatPassBeforeAJobAttemptStalls() {
    return Stream.of(
        arguments(
            named(
                "the default session timeout and a first segment of 90 s",
                StreamingProperties.builder().build()),
            sessionWithAFirstSegmentOf90Seconds()),
        arguments(
            named(
                "a session timeout below the stall threshold",
                StreamingProperties.builder().sessionTimeout(Duration.ofSeconds(5)).build()),
            defaultSessionBuilder().build()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionTimeoutsThatPassBeforeAJobAttemptStalls")
  @DisplayName("Should give up on a held request when no job attempt makes progress")
  void shouldGiveUpOnAHeldRequestWhenNoJobAttemptMakesProgress(
      StreamingProperties properties, StreamSession played) throws Exception {
    startPlaying(played, properties);

    try (var request = heldFirstSegmentRequest()) {
      letTimePass(request, Duration.ofMinutes(10));

      assertThat(request.isDone())
          .as(
              "answered within 10 minutes, after %d started job attempts and %d sweeps that"
                  + " stopped one",
              worker.getStartedRequests().size(), worker.stopCount(session.getSessionId()))
          .isTrue();
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }
  }

  @Test
  @DisplayName(
      "Should wait half the session timeout before the next check when the job attempt stalls later")
  void shouldWaitHalfTheSessionTimeoutBeforeTheNextCheckWhenTheJobAttemptStallsLater() {
    startPlaying(
        sessionWithAFirstSegmentOf90Seconds(),
        StreamingProperties.builder().sessionTimeout(Duration.ofSeconds(60)).build());

    try (var _ = heldFirstSegmentRequest()) {
      assertThat(timeUntilNextCheck()).isEqualTo(Duration.ofSeconds(30));
    }
  }

  // The request's own wait ends here in real time, because no wake fires.
  @Test
  @DisplayName(
      "Should count a held request as access again when nothing wakes it for half the session"
          + " timeout")
  void shouldCountAHeldRequestAsAccessAgainWhenNothingWakesItForHalfTheSessionTimeout() {
    startPlaying(
        defaultSessionBuilder().build(),
        StreamingProperties.builder().sessionTimeout(Duration.ofSeconds(1)).build());

    try (var _ = heldFirstSegmentRequest()) {
      clock.advance(Duration.ofMillis(500));

      await()
          .atMost(BOUND)
          .untilAsserted(() -> assertThat(session.getLastAccessedAt()).isEqualTo(clock.instant()));
    }
  }

  @Test
  @DisplayName(
      "Should replace a job attempt at its stall deadline when earlier checks found it running")
  void shouldReplaceAJobAttemptAtItsStallDeadlineWhenEarlierChecksFoundItRunning() {
    startPlaying(sessionWithAFirstSegmentOf90Seconds(), StreamingProperties.builder().build());
    var started = session.getHandle();

    try (var request = heldFirstSegmentRequest()) {
      letTimePass(request, Duration.ofSeconds(90));
      assertThat(session.getHandle()).as("before the stall deadline").isEqualTo(started);

      // The 10 s stall threshold after the 90 s that the first segment may take.
      letTimePass(request, Duration.ofSeconds(10));
      assertThat(session.getHandle()).as("at the stall deadline").isNotEqualTo(started);
    }
  }

  // Moves the clock from one event to the next: the scheduler sweeps, and a held request that
  // nothing wakes checks again when its wait ends.
  private void letTimePass(BoundedTask<SegmentDelivery> request, Duration duration) {
    var end = clock.instant().plus(duration);
    var nextSweep = clock.instant().plus(TIME_BEFORE_FIRST_SWEEP);
    while (!request.isDone() && clock.instant().isBefore(end)) {
      if (nextCheck.isAfter(nextSweep)) {
        moveClockTo(nextSweep);
        sweep(request);
        nextSweep = nextSweep.plus(TIME_BETWEEN_SWEEPS);
      } else {
        moveClockTo(nextCheck);
        worker
            .heldSegmentRequests()
            .wakeVariant(session.getSessionId(), StreamSession.defaultVariant());
        awaitNextWait(request);
      }
    }
  }

  private void moveClockTo(Instant next) {
    clock.advance(Duration.between(clock.instant(), next));
  }

  private void sweep(BoundedTask<SegmentDelivery> request) {
    var stops = worker.stopCount(session.getSessionId());
    reaper.reapSessions();
    if (worker.stopCount(session.getSessionId()) > stops) {
      // The end of the job attempt woke the request.
      awaitNextWait(request);
    }
  }

  private BoundedTask<SegmentDelivery> heldFirstSegmentRequest() {
    var request =
        BoundedTask.start(() ->
            coordinator.deliver(
                session.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s"));
    awaitNextWait(request);
    return request;
  }

  // A fired wake leaves the count at once, so a counted request that waits has checked since.
  private void awaitNextWait(BoundedTask<SegmentDelivery> request) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() ->
            request.isDone()
                || (worker.heldRequestCount() == 1 && request.isAwaitingALatchWithDeadline()));
    nextCheck = clock.instant().plus(timeUntilNextCheck());
  }

  private Duration timeUntilNextCheck() {
    return lifecycle.timeUntilNextCheck(session.getSessionId(), StreamSession.defaultVariant());
  }

  private static StreamSession sessionWithAFirstSegmentOf90Seconds() {
    return copySessionBuilder(
            defaultProbeBuilder()
                .duration(Duration.ofSeconds(102))
                .keyframes(
                    keyframesAt(Duration.ZERO, Duration.ofSeconds(90), Duration.ofSeconds(96)))
                .build())
        .build();
  }

  private void startPlaying(StreamSession played, StreamingProperties properties) {
    session = played;
    var registry = new FakeRuntimeStreamSessionRegistry();
    var streamingService = new FakeCreatingStreamingService(registry);
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(worker)
            .segmentStore(new FakeSegmentStore())
            .properties(properties)
            .runtimeRegistry(registry)
            .clock(clock)
            .heldRequests(worker.heldSegmentRequests())
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    reaper =
        SessionReaper.builder()
            .streamingService(streamingService)
            .properties(properties)
            .producerLifecycle(lifecycle)
            .playbackSessionService(playbackServiceBuilder(streamingService).clock(clock).build())
            .serverSettings(defaultServerSettings())
            .segmentFolderSpace(() -> 1.0)
            .meterRegistry(meters)
            .containedFailures(new ContainedFailureMetrics(meters))
            .clock(clock)
            .build();
    registry.save(session);
    lifecycle.startFirstListedVariant(session);
  }
}
