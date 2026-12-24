package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StoredSegments.bytes;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A stream session starts again at once, while its earlier start is still cleaned up. */
@Tag("UnitTest")
@DisplayName("Stream Session Restart During Cleanup Tests")
class StreamSessionRestartDuringCleanupTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String VARIANT = "480p";
  private static final String INITIALIZATION_SEGMENT = "480p/init.mp4";
  private static final String SEGMENT = "480p/segment0.m4s";
  private static final byte[] EARLIER = "moof mdat of the ended start".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();

  private final UUID streamSessionId = UUID.randomUUID();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private final CountDownLatch cleanupReached = new CountDownLatch(1);
  private final CountDownLatch cleanupMayGoOn = new CountDownLatch(1);
  private SegmentDeliveryCoordinator coordinator;
  private StreamSessionService streaming;

  @BeforeEach
  void setUp() {
    var properties = StreamingProperties.builder().build();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    coordinator = rig.coordinator();
    streaming =
        streamSessionServiceBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(properties)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  // The stop of a job attempt can wait for the worker, or for a file that is being moved.
  @Test
  @DisplayName(
      "Should serve the restart and keep its job attempt and segment when the stop of the earlier"
          + " start's job attempt hangs")
  void shouldServeTheRestartAndKeepWhatItHasWhenTheStopOfTheEarlierJobAttemptHangs()
      throws Exception {
    var ended = started();
    play(ended);
    segments.addSegment(ended.getRegistration(), SEGMENT, EARLIER);
    assertThat(bytes(request(ended))).isEqualTo(EARLIER);
    workers.duringNextStreamSessionEnd(this::hang);

    try (var ending =
        BoundedTask.start(() -> streaming.endStreamSession(ended.getRegistration()))) {
      awaitWithinBound(cleanupReached);
      var restarted = started();

      try (var playing = BoundedTask.start(() -> play(restarted))) {
        playing.await(BOUND);
      }

      segments.addSegment(restarted.getRegistration(), SEGMENT, LATER);
      assertThat(bytes(request(restarted))).isEqualTo(LATER);

      cleanupMayGoOn.countDown();
      ending.await(BOUND);

      assertRuns(restarted);
      assertThat(workers.isRunning(ended.getRegistration(), VARIANT)).isFalse();
      assertThat(bytes(request(restarted))).isEqualTo(LATER);
      assertThat(streaming.findSession(streamSessionId)).containsSame(restarted);
    }
  }

  private StreamSession started() {
    var session =
        defaultLadderSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(streamSessionId))
            .build();
    assertThat(streaming.startAgain(session)).isTrue();
    return session;
  }

  // The player's request for the initialization segment starts the variant's job attempt.
  private void play(StreamSession session) {
    var registration = session.getRegistration();
    segments.addSegment(registration, INITIALIZATION_SEGMENT, EARLIER);
    bytes(coordinator.deliver(registration, VARIANT, INITIALIZATION_SEGMENT));
    assertRuns(session);
  }

  private SegmentDelivery request(StreamSession session) {
    return coordinator.deliver(session.getRegistration(), VARIANT, SEGMENT);
  }

  private void assertRuns(StreamSession session) {
    assertThat(workers.isRunning(session.getRegistration(), VARIANT)).isTrue();
  }

  private void hang() {
    cleanupReached.countDown();
    awaitWithinBound(cleanupMayGoOn);
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the race point", interrupted);
    }
  }
}
