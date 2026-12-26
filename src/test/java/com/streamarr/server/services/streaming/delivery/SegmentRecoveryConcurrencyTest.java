package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.JobAttemptPauserFixture.jobAttemptPauserBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.fixtures.UnservedSegmentsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Segment Recovery Concurrency Tests")
class SegmentRecoveryConcurrencyTest {
  private FakeSegmentStore store;
  private FakeRuntimeStreamSessionRegistry registry;
  private MutableClock clock;
  private StreamingProperties properties;

  @BeforeEach
  void setUp() {
    store = new FakeSegmentStore();
    registry = new FakeRuntimeStreamSessionRegistry();
    clock = new MutableClock();
    properties = StreamingProperties.builder().build();
  }

  private StreamingRig rigWith(FakeTranscodeExecutor executor) {
    return rigWith(executor, new MutexFactory<>());
  }

  private StreamingRig rigWith(
      FakeTranscodeExecutor executor, MutexFactory<StreamSessionRegistration> sessionMutex) {
    return StreamingRigFixture.streamingRigBuilder()
        .sessionMutex(sessionMutex)
        .transcodeExecutor(executor)
        .segmentStore(store)
        .runtimeRegistry(registry)
        .properties(properties)
        .clock(clock)
        .heldRequests(executor.heldSegmentRequests())
        .build();
  }

  @Test
  @DisplayName(
      "Should preserve the final producer when its requested init segment arrives during recovery")
  void shouldPreserveFinalProducerWhenItsRequestedInitSegmentArrivesDuringRecovery() {
    var executor = new PublishingTargetsExecutor();
    var rig = rigWith(executor);
    var session = defaultSessionBuilder().build();
    var sessionId = session.getStreamSessionId();
    registry.register(session);
    rig.lifecycle().startListedVariant(session, firstListedVariant(session));
    executor.markDead(sessionId);
    rig.lifecycle()
        .recoverResolved(
            earliestArrivingSegmentRequestBuilder()
                .registration(reg(sessionId))
                .segmentName("init.mp4")
                .build())
        .result();
    var replacementAttempt = session.getHandle().orElseThrow().attemptId();
    clock.advance(properties.producerStallThreshold().plus(properties.targetSegmentDuration()));
    executor.onNextLookup = () -> store.addSegment(reg(sessionId), "init.mp4", new byte[] {1});

    var result =
        rig.lifecycle()
            .recoverResolved(
                earliestArrivingSegmentRequestBuilder()
                    .registration(reg(sessionId))
                    .segmentName("init.mp4")
                    .build())
            .result();

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(replacementAttempt);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(executor.getStoppedVariants()).isEmpty();
    assertThat(
            rig.coordinator().deliver(reg(sessionId), StreamSession.defaultVariant(), "init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should preserve the producer when publication advances during recovery target lookup")
  void shouldPreserveProducerWhenPublicationAdvancesDuringRecoveryTargetLookup() {
    var executor = new PublishingTargetsExecutor();
    var rig = rigWith(executor);
    var session = defaultSessionBuilder().build();
    var sessionId = session.getStreamSessionId();
    registry.register(session);
    rig.lifecycle().startListedVariant(session, firstListedVariant(session));
    var originalAttempt = session.getHandle().orElseThrow().attemptId();
    rig.lifecycle()
        .recoverResolved(
            earliestArrivingSegmentRequestBuilder()
                .registration(reg(sessionId))
                .segmentName("init.mp4")
                .build())
        .result();
    clock.advance(properties.producerStallThreshold().plus(properties.targetSegmentDuration()));
    executor.onNextLookup =
        () -> store.addSegment(reg(sessionId), "segment0.m4s", new byte[] {0x47});

    var result =
        rig.lifecycle()
            .recoverResolved(
                earliestArrivingSegmentRequestBuilder()
                    .registration(reg(sessionId))
                    .segmentName("init.mp4")
                    .build())
            .result();

    assertThat(result).isEqualTo(RecoveryResult.WAITING);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(originalAttempt);
    assertThat(executor.getStoppedVariants()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should reset the recovery budget when a seek races an accepted or refused replacement")
  void shouldResetRecoveryBudgetWhenSeekRacesAcceptedOrRefusedReplacement(boolean refused)
      throws Exception {
    var executor = new StartGateExecutor();
    var sessionMutex = new ContendedLock();
    var rig = rigWith(executor, sessionMutex.factory());
    var session = defaultSessionBuilder().build();
    var sessionId = session.getStreamSessionId();
    registry.register(session);
    rig.lifecycle().startListedVariant(session, firstListedVariant(session));
    executor.markDead(sessionId);
    if (refused) {
      executor.refuseTarget(ExecutionTargetId.LOCAL);
    }

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        var recovery =
            threads.submit(() ->
                rig.lifecycle()
                    .recoverResolved(
                        earliestArrivingSegmentRequestBuilder()
                            .registration(reg(sessionId))
                            .segmentName("segment0.m4s")
                            .build())
                    .result());
        await(executor.starting);
        var seek =
            threads.submit(() -> {
              rig.lifecycle()
                  .recoverResolved(
                      earliestArrivingSegmentRequestBuilder()
                          .registration(reg(sessionId))
                          .segmentName("segment50.m4s")
                          .build())
                  .result();
            });
        // The replacement's dispatch holds the session mutex, so the seek waits for it there.
        await(sessionMutex.contended);
        executor.proceed.countDown();
        recovery.get(5, TimeUnit.SECONDS);
        seek.get(5, TimeUnit.SECONDS);

        assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
        assertThat(session.getHandle().orElseThrow().startSequenceNumber()).isEqualTo(50);

        executor.acceptTarget(ExecutionTargetId.LOCAL);
        executor.markDead(sessionId);
        assertThat(
                rig.lifecycle()
                    .recoverResolved(
                        earliestArrivingSegmentRequestBuilder()
                            .registration(reg(sessionId))
                            .segmentName("segment50.m4s")
                            .build())
                    .result())
            .isEqualTo(RecoveryResult.WAITING);
        assertThat(executor.isRunning(reg(sessionId), StreamSession.defaultVariant())).isTrue();
        store.addSegment(reg(sessionId), "segment50.m4s", new byte[] {0x47});
        assertThat(
                rig.coordinator()
                    .deliver(reg(sessionId), StreamSession.defaultVariant(), "segment50.m4s"))
            .isInstanceOf(SegmentDelivery.Ready.class);
      } finally {
        executor.proceed.countDown();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should keep the replacement healthy when two segment requests recover a dead or stalled producer")
  void shouldKeepReplacementHealthyWhenTwoSegmentRequestsRecoverDeadOrStalledProducer(
      boolean stalled) throws Exception {
    var race = new RecoveryRace(store);
    var lifecycle =
        ProducerLifecycleService.builder()
            .connectedWorkers(race.executor)
            .jobAttemptControl(race.executor)
            .eventPublisher(new CapturingEventPublisher())
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(race.mutexFactory())
            .unservedSegments(UnservedSegmentsFixture.unservedSegments())
            .clock(clock)
            .jobAttemptPauser(
                jobAttemptPauserBuilder()
                    .jobAttemptControl(race.executor)
                    .pauseCommands(race.executor)
                    .runtimeRegistry(registry)
                    .properties(properties)
                    .build())
            .build();
    var coordinator =
        SegmentDeliveryCoordinator.builder()
            .segmentStore(store)
            .producerLifecycle(lifecycle)
            .heldRequests(race.executor.heldSegmentRequests())
            .eventPublisher(new CapturingEventPublisher())
            .unservedSegments(UnservedSegmentsFixture.unservedSegments())
            .runtimeRegistry(registry)
            .passedOverAudioSegments(new PassedOverAudioSegments(registry))
            .answeredWithoutSegment(new AnsweredWithoutSegmentMetrics(new SimpleMeterRegistry()))
            .nanoClock(System::nanoTime)
            .build();
    var session = defaultSessionBuilder().build();
    var sessionId = session.getStreamSessionId();
    registry.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    lifecycle
        .recoverResolved(
            earliestArrivingSegmentRequestBuilder()
                .registration(reg(sessionId))
                .segmentName("segment0.m4s")
                .build())
        .result();
    if (stalled) {
      clock.advance(properties.producerStallThreshold().plus(properties.targetSegmentDuration()));
    }

    if (!stalled) {
      race.executor.markDead(sessionId);
    }

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        var first =
            threads.submit(() -> {
              race.first = Thread.currentThread();
              try {
                return coordinator.deliver(
                    reg(sessionId), StreamSession.defaultVariant(), "segment0.m4s");
              } finally {
                race.firstFinished.countDown();
              }
            });
        await(race.lookingUpTargets);
        var second =
            threads.submit(() -> {
              race.second = Thread.currentThread();
              return coordinator.deliver(
                  reg(sessionId), StreamSession.defaultVariant(), "segment0.m4s");
            });

        assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(second.get(5, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
      } finally {
        store.addSegment(reg(sessionId), "segment0.m4s", new byte[] {0x47});
        race.continueRecovery.countDown();
        race.firstFinished.countDown();
      }
    }

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(race.executor.isRunning(reg(sessionId), StreamSession.defaultVariant())).isTrue();
    assertThat(race.executor.getStartedTargets()).containsExactly(ExecutionTargetId.LOCAL);
    assertThat(race.executor.getStoppedVariants()).hasSize(stalled ? 1 : 0);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(5, TimeUnit.SECONDS)).as("recovery race gate reached").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at recovery race gate", e);
    }
  }

  // Signals when a thread waits for the mutex while another thread holds it.
  private static final class ContendedLock extends ReentrantLock {
    private final CountDownLatch contended = new CountDownLatch(1);

    @Override
    public void lock() {
      if (isLocked() && !isHeldByCurrentThread()) {
        contended.countDown();
      }

      super.lock();
    }

    private MutexFactory<StreamSessionRegistration> factory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(StreamSessionRegistration registration) {
          return ContendedLock.this;
        }
      };
    }
  }

  private static final class StartGateExecutor extends FakeTranscodeExecutor {
    private final CountDownLatch starting = new CountDownLatch(1);
    private final CountDownLatch proceed = new CountDownLatch(1);

    @Override
    public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
      starting.countDown();
      await(proceed);
      return super.start(request, target);
    }
  }

  private static final class PublishingTargetsExecutor extends FakeTranscodeExecutor {
    private Runnable onNextLookup;

    @Override
    public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
      var publication = onNextLookup;
      onNextLookup = null;
      if (publication != null) {
        publication.run();
      }

      return super.executionTargets(requirements);
    }
  }

  private static final class RecoveryRace {

    private final CountDownLatch lookingUpTargets = new CountDownLatch(1);
    private final CountDownLatch continueRecovery = new CountDownLatch(1);
    private final CountDownLatch firstFinished = new CountDownLatch(1);
    private final AtomicBoolean serialized = new AtomicBoolean();
    private final ReentrantLock lock = new RecoveryLock();
    private final FakeTranscodeExecutor executor;
    private volatile Thread first;
    private volatile Thread second;

    private RecoveryRace(FakeSegmentStore store) {
      executor = new RacingExecutor(store);
    }

    private MutexFactory<StreamSessionRegistration> mutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(StreamSessionRegistration registration) {
          return lock;
        }
      };
    }

    private final class RecoveryLock extends ReentrantLock {

      @Override
      public void lock() {
        // Permit serialization too: a waiter holding the mutex must not wait for its contender
        // to acquire that same mutex before the external target lookup can finish.
        if (Thread.currentThread() == second && isLocked()) {
          serialized.set(true);
          continueRecovery.countDown();
        }

        super.lock();
      }
    }

    private final class RacingExecutor extends FakeTranscodeExecutor {

      private final FakeSegmentStore store;
      private final AtomicBoolean pauseLookup = new AtomicBoolean(true);

      private RacingExecutor(FakeSegmentStore store) {
        this.store = store;
      }

      @Override
      public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
        if (Thread.currentThread() == first && pauseLookup.compareAndSet(true, false)) {
          lookingUpTargets.countDown();
          await(continueRecovery);
        }

        return super.executionTargets(requirements);
      }

      @Override
      public boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
        var sessionId = registration.streamSessionId();
        var running = super.isRunning(registration, variantLabel);
        if (running && !getStartedTargets().isEmpty() && Thread.currentThread() == second) {
          continueRecovery.countDown();
          awaitUnserializedWaiter();
          uploadFirstSegment(sessionId, variantLabel);
        }

        if (running && !getStartedTargets().isEmpty() && Thread.currentThread() == first) {
          uploadFirstSegment(sessionId, variantLabel);
        }

        return running;
      }

      // Stores segment 0, then wakes the requests held on its variant, as a worker's upload does.
      private void uploadFirstSegment(UUID sessionId, String variantLabel) {
        store.addSegment(reg(sessionId), "segment0.m4s", new byte[] {0x47});
        heldSegmentRequests().wakeVariant(reg(sessionId), variantLabel);
      }

      private void awaitUnserializedWaiter() {
        if (!serialized.get()) {
          await(firstFinished);
        }
      }
    }
  }
}
