package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StoredSegments.bytes;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SessionDeliveryCleanup;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Two stream sessions end together, as during a track switch. */
@Tag("UnitTest")
@DisplayName("Stream Session Cleanup Failure Tests")
class StreamSessionCleanupFailureTest {

  private static final String VARIANT = "480p";
  private static final String INITIALIZATION_SEGMENT = "480p/init.mp4";
  private static final String FAILURE = "The step fails";

  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private Runnable duringNextWake = () -> {};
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
            .deliveryCoordinator(
                new SessionDeliveryCleanup() {
                  @Override
                  public void wakeHeldRequests(StreamSessionRegistration registration) {
                    var callback = duringNextWake;
                    duringNextWake = () -> {};
                    callback.run();
                    coordinator.wakeHeldRequests(registration);
                  }

                  @Override
                  public void forgetSession(StreamSessionRegistration registration) {
                    coordinator.forgetSession(registration);
                  }
                })
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  // Nothing finds a stream session that left the registry, so nothing else would free its worker
  // slot and its disk space.
  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("failingSteps")
  @DisplayName(
      "Should stop the second stream session's job attempt and delete the segments of both when a"
          + " step for the first one fails")
  void shouldStopTheSecondsJobAttemptAndDeleteTheSegmentsOfBothWhenAStepForTheFirstFails(
      Step step, Failure failure) {
    var first = playing();
    var second = playing();
    failNext(step, failure);

    assertThatThrownBy(() ->
            streaming.endStreamSessions(List.of(first.getRegistration(), second.getRegistration())))
        .isInstanceOf(failure.type)
        .hasMessage(FAILURE);

    assertThat(streaming.getAllSessions()).isEmpty();
    assertThat(workers.isRunning(second.getRegistration(), VARIANT)).isFalse();
    assertThat(List.of(first, second)).noneMatch(this::hasSegments);
  }

  private static Stream<Arguments> failingSteps() {
    return Stream.of(Step.values())
        .flatMap(step -> Stream.of(Failure.values()).map(failure -> Arguments.of(step, failure)));
  }

  private enum Step {
    WAKE_OF_THE_HELD_REQUESTS,
    STOP_OF_THE_JOB_ATTEMPT,
    DELETION_OF_THE_SEGMENTS
  }

  @RequiredArgsConstructor
  private enum Failure {
    EXCEPTION(
        IllegalStateException.class,
        () -> {
          throw new IllegalStateException(FAILURE);
        }),
    ERROR(
        StackOverflowError.class,
        () -> {
          throw new StackOverflowError(FAILURE);
        });

    private final Class<? extends Throwable> type;
    private final Runnable thrower;
  }

  private void failNext(Step step, Failure failure) {
    switch (step) {
      case WAKE_OF_THE_HELD_REQUESTS -> duringNextWake = failure.thrower;
      case STOP_OF_THE_JOB_ATTEMPT -> workers.duringNextStreamSessionEnd(failure.thrower);
      case DELETION_OF_THE_SEGMENTS -> segments.duringNextDeletion(failure.thrower);
    }
  }

  // The player's request for the initialization segment starts the variant's job attempt.
  private StreamSession playing() {
    var session = defaultLadderSessionBuilder().build();
    var registration = session.getRegistration();
    assertThat(streaming.startAgain(session)).isTrue();
    segments.addSegment(registration, INITIALIZATION_SEGMENT, new byte[] {1});
    bytes(coordinator.deliver(registration, VARIANT, INITIALIZATION_SEGMENT));
    assertThat(workers.isRunning(registration, VARIANT)).isTrue();
    return session;
  }

  private boolean hasSegments(StreamSession session) {
    return segments.segmentExists(session.getRegistration(), INITIALIZATION_SEGMENT);
  }
}
