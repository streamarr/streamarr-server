package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The streaming service and the fakes that stand in for it end an idle stream session alike. */
@Tag("UnitTest")
@DisplayName("Idle Session End Tests")
class IdleSessionEndTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private final StreamSession ended = defaultSessionBuilder().build();
  private final StreamSession startedAgain =
      defaultSessionBuilder()
          .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
          .build();

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName(
      "Should start the stream session again at once when the cleanup of the ended one has yet to"
          + " run")
  void shouldStartTheStreamSessionAgainAtOnceWhenTheCleanupOfTheEndedOneHasYetToRun(
      Implementation implementation, Cause cause) {
    var service = holdingTheEndedSession(implementation);
    var answersBeforeTheCleanup = new ArrayList<Boolean>();

    cause.end(
        service,
        ended.getRegistration(),
        _ -> answersBeforeTheCleanup.add(service.startAgain(startedAgain)));

    assertThat(answersBeforeTheCleanup).containsExactly(true);
    assertThat(service.findSession(ended.getStreamSessionId())).containsSame(startedAgain);
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName(
      "Should start the stream session again at once when a request arrives just after its"
          + " removal")
  void shouldStartTheStreamSessionAgainAtOnceWhenARequestArrivesJustAfterItsRemoval(
      Implementation implementation, Cause cause) {
    var service = holdingTheEndedSession(implementation);
    var removed = new CountDownLatch(1);
    var requestArrived = new CountDownLatch(1);
    var answersBeforeTheCleanup = new ArrayList<Boolean>();

    try (var request =
        BoundedTask.start(() -> {
          awaitWithinBound(removed);
          mutexes.beforeThisThreadsNextLock(requestArrived::countDown);
          var answer = service.startAgain(startedAgain);
          requestArrived.countDown();
          return answer;
        })) {
      registry.afterNextConditionalRemoval(() -> {
        removed.countDown();
        awaitWithinBound(requestArrived);
        mutexes.afterThisThreadsNextUnlock(() -> answerOf(request));
      });

      cause.end(
          service, ended.getRegistration(), _ -> answersBeforeTheCleanup.add(answerOf(request)));
    }

    assertThat(answersBeforeTheCleanup).containsExactly(true);
    assertThat(service.findSession(ended.getStreamSessionId())).containsSame(startedAgain);
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName("Should remove the stream session in the step that closes its playback session")
  void shouldRemoveTheStreamSessionInTheStepThatClosesItsPlaybackSession(
      Implementation implementation, Cause cause) {
    var service = holdingTheEndedSession(implementation);
    var heldAroundTheRemoval = new ArrayList<Boolean>();

    cause.end(
        service,
        ended.getRegistration(),
        new PlaybackSessionClose() {
          @Override
          public Optional<StreamSession> inOneStepWith(Supplier<Optional<StreamSession>> removal) {
            heldAroundTheRemoval.add(service.findSession(ended.getRegistration()).isPresent());
            var removed = removal.get();
            heldAroundTheRemoval.add(service.findSession(ended.getRegistration()).isPresent());
            return removed;
          }

          @Override
          public void afterTheRemovalOf(StreamSession removed) {
            assertThat(removed).isSameAs(ended);
          }
        });

    assertThat(heldAroundTheRemoval).containsExactly(true, false);
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName("Should end the other stream sessions of the playback session that closed")
  void shouldEndTheOtherStreamSessionsOfThePlaybackSessionThatClosed(
      Implementation implementation, Cause cause) {
    var service = holdingTheEndedSession(implementation);
    var other = defaultSessionBuilder().build();
    registry.register(other);

    cause.end(
        service,
        ended.getRegistration(),
        new PlaybackSessionClose() {
          @Override
          public Set<StreamSessionRegistration> othersToEnd() {
            return Set.of(other.getRegistration());
          }

          @Override
          public void afterTheRemovalOf(StreamSession removed) {
            assertThat(removed).isSameAs(ended);
          }
        });

    assertThat(service.getAllSessions()).isEmpty();
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName("Should keep the stream session when no step closes its playback session")
  void shouldKeepTheStreamSessionWhenNoStepClosesItsPlaybackSession(
      Implementation implementation, Cause cause) {
    var service = holdingTheEndedSession(implementation);
    var registration = ended.getRegistration();

    assertThatThrownBy(() -> cause.end(service, registration, null))
        .isInstanceOf(NullPointerException.class);

    assertThat(service.findSession(registration)).containsSame(ended);
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName("Should start the stream session again when closing its playback session failed")
  void shouldStartTheStreamSessionAgainWhenClosingItsPlaybackSessionFailed(
      Implementation implementation, Cause cause) {
    var service = holdingTheEndedSession(implementation);
    var failure = new IllegalStateException("The playback session failed to close");

    assertThatThrownBy(() ->
            cause.end(
                service,
                ended.getRegistration(),
                _ -> {
                  throw failure;
                }))
        .isSameAs(failure);

    assertThat(service.startAgain(startedAgain)).isTrue();
  }

  private StreamingService holdingTheEndedSession(Implementation implementation) {
    registry.register(ended);
    return implementation.on.apply(registry, mutexes);
  }

  private static boolean answerOf(BoundedTask<Boolean> request) {
    try {
      return request.await(BOUND);
    } catch (Exception failure) {
      throw new AssertionError("The request did not answer", failure);
    }
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the race point", interrupted);
    }
  }

  static Stream<Arguments> causesInEachImplementation() {
    return Stream.of(Implementation.values())
        .flatMap(implementation ->
            Stream.of(Cause.values()).map(cause -> Arguments.of(implementation, cause)));
  }

  @RequiredArgsConstructor
  enum Implementation {
    STREAMING_SERVICE(IdleSessionEndTest::streamingService),
    FAKE((streamSessions, _) -> new FakeStreamingService(streamSessions)),
    CREATING_FAKE((streamSessions, _) -> new FakeCreatingStreamingService(streamSessions));

    private final BiFunction<
            FakeRuntimeStreamSessionRegistry, PausingMutexFactory, StreamingService>
        on;
  }

  @RequiredArgsConstructor
  enum Cause {
    RETENTION(StreamingService::endSessionIfLastAccessedBefore),
    DISK_PRESSURE(StreamingService::evictSessionIfLastAccessedBefore);

    private final ConditionalEnd conditionalEnd;

    private void end(
        StreamingService service,
        StreamSessionRegistration registration,
        PlaybackSessionClose close) {
      assertThat(conditionalEnd.end(service, registration, Instant.MAX, close)).isTrue();
    }
  }

  private interface ConditionalEnd {
    boolean end(
        StreamingService service,
        StreamSessionRegistration registration,
        Instant cutoff,
        PlaybackSessionClose close);
  }

  private static StreamingService streamingService(
      FakeRuntimeStreamSessionRegistry registry, PausingMutexFactory mutexes) {
    var executor = new FakeTranscodeExecutor();
    var segmentStore = new FakeSegmentStore();
    var properties =
        StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .build();
    return streamSessionServiceBuilder()
        .connectedWorkers(executor)
        .segmentStore(segmentStore)
        .properties(properties)
        .runtimeRegistry(registry)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .build();
  }
}
