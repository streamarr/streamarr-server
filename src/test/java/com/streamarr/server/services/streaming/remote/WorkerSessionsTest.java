package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.startBlocked;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.GatedDispatchObserver;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.VariantJob;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Worker Sessions Tests")
class WorkerSessionsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  @Test
  @DisplayName("Should reject worker sessions when their configuration is missing")
  void shouldRejectWorkerSessionsWhenTheirConfigurationIsMissing() {
    var listener = new WorkerSessionServer(WorkerSessionServerConfiguration.builder().build());
    var segmentStore = new FakeSegmentStore();
    var meterRegistry = new SimpleMeterRegistry();

    assertThatNullPointerException()
        .isThrownBy(() ->
            WorkerSessions.builder()
                .stillRegistered(_ -> true)
                .eventPublisher(new CapturingEventPublisher())
                .configuration(null)
                .listener(listener)
                .segmentStore(segmentStore)
                .meterRegistry(meterRegistry)
                .build())
        .withMessageContaining("configuration");
  }

  @Test
  @DisplayName("Should reject worker sessions when their segment store is missing")
  void shouldRejectWorkerSessionsWhenTheirSegmentStoreIsMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().port(0).build();
    var listener = new WorkerSessionServer(configuration);
    var meterRegistry = new SimpleMeterRegistry();

    assertThatNullPointerException()
        .isThrownBy(() ->
            WorkerSessions.builder()
                .stillRegistered(_ -> true)
                .eventPublisher(new CapturingEventPublisher())
                .configuration(configuration)
                .listener(listener)
                .segmentStore(null)
                .meterRegistry(meterRegistry)
                .build())
        .withMessageContaining("segmentStore");
  }

  @Test
  @DisplayName("Should reject worker sessions when their meter registry is missing")
  void shouldRejectWorkerSessionsWhenTheirMeterRegistryIsMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().port(0).build();
    var listener = new WorkerSessionServer(configuration);
    var segmentStore = new FakeSegmentStore();

    assertThatNullPointerException()
        .isThrownBy(() ->
            WorkerSessions.builder()
                .stillRegistered(_ -> true)
                .eventPublisher(new CapturingEventPublisher())
                .configuration(configuration)
                .listener(listener)
                .segmentStore(segmentStore)
                .meterRegistry(null)
                .build())
        .withMessageContaining("meterRegistry");
  }

  @Test
  @DisplayName("Should reject a probe dispatch when the worker sessions have not started")
  void shouldRejectProbeDispatchWhenTheWorkerSessionsHaveNotStarted() {
    var sessions = unstartedSessions();
    var request = ProbeRequest.getDefaultInstance();

    assertNotStarted(() -> sessions.dispatchProbe(request));
  }

  @Test
  @DisplayName("Should report no probe capacity when the worker sessions have not started")
  void shouldReportNoProbeCapacityWhenTheWorkerSessionsHaveNotStarted() {
    var sessions = unstartedSessions();

    assertThat(sessions.probeCapacity(UUID.randomUUID(), ProbeVersion.CURRENT))
        .isEqualTo(ProbeCapacity.NONE);
  }

  @Test
  @DisplayName("Should reject worker sessions when their event publisher is missing")
  void shouldRejectWorkerSessionsWhenTheirEventPublisherIsMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().port(0).build();
    var listener = new WorkerSessionServer(configuration);
    var segmentStore = new FakeSegmentStore();
    var meters = new SimpleMeterRegistry();

    assertThatNullPointerException()
        .isThrownBy(() ->
            WorkerSessions.builder()
                .stillRegistered(_ -> true)
                .configuration(configuration)
                .listener(listener)
                .segmentStore(segmentStore)
                .meterRegistry(meters)
                .build())
        .withMessageContaining("eventPublisher");
  }

  @Test
  @DisplayName("Should reject worker sessions when their listener is missing")
  void shouldRejectWorkerSessionsWhenTheirListenerIsMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().port(0).build();
    var segmentStore = new FakeSegmentStore();
    var meters = new SimpleMeterRegistry();

    assertThatNullPointerException()
        .isThrownBy(() ->
            WorkerSessions.builder()
                .stillRegistered(_ -> true)
                .eventPublisher(new CapturingEventPublisher())
                .configuration(configuration)
                .segmentStore(segmentStore)
                .meterRegistry(meters)
                .build())
        .withMessageContaining("listener");
  }

  private WorkerSessions unstartedSessions() {
    var configuration = WorkerSessionServerConfiguration.builder().port(0).build();
    return WorkerSessions.builder()
        .stillRegistered(_ -> true)
        .eventPublisher(new CapturingEventPublisher())
        .configuration(configuration)
        .listener(new WorkerSessionServer(configuration))
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }

  @Test
  @DisplayName("Should fail fast for every capability when the sessions have not been started")
  void shouldFailFastForEveryCapabilityWhenTheSessionsHaveNotBeenStarted() {
    var sessions = unstartedSessions();
    var sourceNamespaceId = UUID.randomUUID();
    var job = VariantJob.getDefaultInstance();
    var pinnedEncoder = WorkerVerifiedEncoderFixture.libx264();

    assertNotStarted(
        () -> sessions.eligibleWorkers(sourceNamespaceId, streamCopyDecision(), Optional.empty()));
    assertNotStarted(() ->
        sessions.eligibleWorkers(
            sourceNamespaceId, streamCopyDecision(), Optional.of(pinnedEncoder)));
    assertNotStarted(() ->
        sessions.availableSlots(
            sourceNamespaceId, streamCopyDecision(), Optional.of(pinnedEncoder)));
    assertNotStarted(() -> sessions.dispatch(registered(job), Optional.of(pinnedEncoder)));
    assertNotStarted(() -> sessions.hasConnectedWorker(sourceNamespaceId));
    assertNotStarted(() -> sessions.encoders(sourceNamespaceId, FREE_NOW));
    assertNotStarted(() -> sessions.encoders(sourceNamespaceId, VERIFIED));
    assertNotStarted(() -> sessions.stopVariant(reg(UUID.randomUUID()), "720p", UUID.randomUUID()));
    assertNotStarted(() ->
        sessions.stopLeftVariant(
            LeftVariantStop.builder()
                .registration(reg(UUID.randomUUID()))
                .leftLabel("720p")
                .attemptId(UUID.randomUUID())
                .roomStillNeeded(() -> true)
                .build()));
    assertNotStarted(() -> sessions.stopStreamSession(reg(UUID.randomUUID())));
    assertNotStarted(() -> sessions.isRunningWithoutKnownFailure(reg(UUID.randomUUID()), "720p"));
    assertNotStarted(() -> sessions.terminalFailure(reg(UUID.randomUUID())));
    assertNotStarted(
        () -> sessions.takeStartRefusedAsFull(reg(UUID.randomUUID()), UUID.randomUUID()));
    assertNotStarted(() -> sessions.stopStreamSessionAndForgetFailures(reg(UUID.randomUUID())));
  }

  @Test
  @DisplayName("Should reject a pinned dispatch when its pinned encoder is missing")
  void shouldRejectPinnedDispatchWhenItsPinnedEncoderIsMissing() {
    var sessions = unstartedSessions();
    var job = VariantJob.getDefaultInstance();

    assertThatNullPointerException()
        .isThrownBy(() -> sessions.dispatch(registered(job), null))
        .withMessageContaining("pinnedEncoder");
  }

  @Test
  @DisplayName("Should reject a pinned targeted dispatch when its pinned encoder is missing")
  void shouldRejectPinnedTargetedDispatchWhenItsPinnedEncoderIsMissing() {
    var sessions = unstartedSessions();
    var target = new ExecutionTargetId("worker-session");
    var job = VariantJob.getDefaultInstance();

    assertThatNullPointerException()
        .isThrownBy(() -> sessions.dispatchTo(target, registered(job), null))
        .withMessageContaining("pinnedEncoder");
  }

  @Test
  @DisplayName("Should reject a pinned eligible-worker lookup when its pinned encoder is missing")
  void shouldRejectPinnedEligibleWorkerLookupWhenItsPinnedEncoderIsMissing() {
    var sessions = unstartedSessions();
    var sourceNamespaceId = UUID.randomUUID();

    var decision = streamCopyDecision();

    assertThatNullPointerException()
        .isThrownBy(() -> sessions.eligibleWorkers(sourceNamespaceId, decision, null))
        .withMessageContaining("pinnedEncoder");
  }

  @ParameterizedTest(name = "{0} without {1}")
  @MethodSource("callsWithAMissingArgument")
  @DisplayName("Should name the missing argument when a call leaves it out")
  void shouldNameTheMissingArgumentWhenACallLeavesItOut(
      String method, String missing, Consumer<WorkerSessions> action) {
    var sessions = unstartedSessions();

    assertThatNullPointerException()
        .as(method)
        .isThrownBy(() -> action.accept(sessions))
        .withMessageContaining(missing);
  }

  private static Stream<Arguments> callsWithAMissingArgument() {
    return Stream.of(
        call("stopLeftVariant", "stop", sessions -> sessions.stopLeftVariant(null)),
        call("stopStreamSession", "registration", sessions -> sessions.stopStreamSession(null)),
        call(
            "stopStreamSessionAndForgetFailures",
            "registration",
            sessions -> sessions.stopStreamSessionAndForgetFailures(null)),
        call("isRunning", "registration", sessions -> sessions.isRunning(null, "720p")),
        call(
            "deliversAudioRenditions",
            "sourceNamespaceId",
            sessions -> sessions.deliversAudioRenditions(null)),
        call("encoders", "scope", sessions -> sessions.encoders(SOURCE_NAMESPACE_ID, null)));
  }

  private static Arguments call(String method, String missing, Consumer<WorkerSessions> action) {
    return Arguments.of(method, missing, action);
  }

  @Test
  @DisplayName("Should require started sessions when dispatch capability is demanded")
  void shouldRequireStartedSessionsWhenDispatchCapabilityIsDemanded() {
    var sessions = unstartedSessions();
    var sourceNamespaceId = UUID.randomUUID();

    assertThatThrownBy(() -> sessions.availableSlots(sourceNamespaceId))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not started");
  }

  private static void assertNotStarted(ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not started");
  }

  @Test
  @DisplayName("Should close idempotently when the sessions were never started")
  void shouldCloseIdempotentlyWhenTheSessionsWereNeverStarted() {
    var sessions = unstartedSessions();

    assertThatNoException()
        .isThrownBy(() -> {
          sessions.close();
          sessions.close();
        });
  }

  @Test
  @DisplayName(
      "Should record how long a thread waited for the lock around all worker sessions when another"
          + " thread sends a job under it")
  void shouldRecordHowLongAThreadWaitedForTheLockWhenAnotherThreadSendsAJobUnderIt()
      throws Exception {
    var time = new MockClock();
    var meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, time);
    var listener = listenerWith(meters);

    try (var dispatch = GatedDispatch.sending(listener)) {
      // The dispatch holds the lock a second longer than the other thread waits for it.
      time.add(Duration.ofSeconds(1));
      try (var question =
          BoundedTask.start(() -> listener.sessions().hasConnectedWorker(SOURCE_NAMESPACE_ID))) {
        await().atMost(BOUND).until(question::isBlockedOnAMonitor);
        time.add(Duration.ofSeconds(3));
        dispatch.release();
        question.await(BOUND);
      }
    }

    assertThat(lockWaits(meters).totalTime(TimeUnit.SECONDS)).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should count a thread that takes the lock around all worker sessions without a wait when it"
          + " works long under the lock")
  void shouldCountAThreadThatTakesTheLockWithoutAWaitWhenItWorksLongUnderTheLock()
      throws Exception {
    var time = new MockClock();
    var meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, time);
    var listener = listenerWith(meters);
    var takenBefore = lockWaits(meters).count();

    try (var dispatch = GatedDispatch.sending(listener)) {
      time.add(Duration.ofSeconds(5));
      dispatch.release();
    }

    assertThat(lockWaits(meters).count()).isEqualTo(takenBefore + 1);
    assertThat(lockWaits(meters).totalTime(TimeUnit.SECONDS)).isZero();
  }

  private static InProcessListener listenerWith(MeterRegistry meters) {
    return InProcessListener.serving(InProcessListener.defaultSessions().meterRegistry(meters));
  }

  private static Timer lockWaits(MeterRegistry meters) {
    return meters.get("streamarr.streaming.worker_sessions_lock_wait").timer();
  }

  enum DispatchKind {
    ORDINARY {
      @Override
      boolean send(WorkerSessions sessions, ReportingWorker worker) {
        return sessions.dispatch(registered(variantJob()), Optional.empty()).isPresent();
      }

      // A later ordinary dispatch waits on the sessions monitor with close, so it may enter first.
      @Override
      List<FutureTask<Boolean>> queueBehindClose(WorkerSessions sessions, ReportingWorker worker) {
        return List.of();
      }
    },
    NAMED {
      @Override
      boolean send(WorkerSessions sessions, ReportingWorker worker) {
        return sessions.dispatchTo(
                worker.executionTarget(), registered(variantJob()), Optional.empty())
            instanceof JobDispatch.Dispatched;
      }

      @Override
      List<FutureTask<Boolean>> queueBehindClose(WorkerSessions sessions, ReportingWorker worker) {
        return List.of(startBlocked(new FutureTask<>(() -> send(sessions, worker))));
      }
    };

    abstract boolean send(WorkerSessions sessions, ReportingWorker worker);

    abstract List<FutureTask<Boolean>> queueBehindClose(
        WorkerSessions sessions, ReportingWorker worker);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(DispatchKind.class)
  @DisplayName(
      "Should close the sessions after the dispatch ends when a dispatch is sending its start")
  void shouldCloseTheSessionsAfterTheDispatchEndsWhenADispatchIsSendingItsStart(DispatchKind kind)
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var gate = new GatedDispatchObserver();
    var worker = ReportingWorker.connect(listener, registration(), gate);
    var close = new FutureTask<Void>(sessions::close, null);
    List<FutureTask<Boolean>> queued;

    try (var sending = BoundedTask.start(() -> kind.send(sessions, worker))) {
      try {
        assertThat(gate.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
        startBlocked(close);
        assertThat(close).isNotDone();
        queued = kind.queueBehindClose(sessions, worker);
      } finally {
        gate.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5))).isTrue();
    }

    close.get(5, TimeUnit.SECONDS);
    assertThat(queued)
        .allSatisfy(late ->
            assertThat(late)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("not started"));
    assertNotStarted(() -> sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID));
  }
}
