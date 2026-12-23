package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// A question about a job attempt takes no lock, and the stop or the start that follows it can wait
// for another stream session's dispatch. A worker's report does not wait, so it can come between.
@Tag("UnitTest")
@DisplayName("Failure During A Lock Wait Tests")
class FailureDuringLockWaitTest {

  private static final Predicate<EstablishWorkerSessionResponse> HAS_START =
      EstablishWorkerSessionResponse::hasStartVariant;

  private static final WorkerVerifiedVideoEncoder SOFTWARE_ENCODER =
      softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264");

  // Well inside the five seconds for which the other dispatch waits.
  private static final Duration BOUND = Duration.ofSeconds(2);

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final MutableClock clock = new MutableClock();
  private final PausingSegmentStore store = new PausingSegmentStore(new FakeSegmentStore());
  private final InProcessListener listener =
      InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
  private final WorkerSessions workerSessions = listener.sessions();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final StreamingRigFixture.StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(workerSessions, SOURCE_NAMESPACE_ID, Path.of("/media")))
          .segmentStore(new FakeSegmentStore())
          .properties(StreamingProperties.builder().build())
          .runtimeRegistry(streamSessions)
          .heldRequests(workerSessions.heldSegmentRequests())
          .eventPublisher(events)
          .clock(clock)
          .build();

  // The two variants take both job slots, so the new viewer's start looks for a left variant.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant when its requested variant fails while"
          + " the stop waits for a dispatch")
  void shouldKeepTheLeftVariantWhenTheRequestedVariantFailsWhileTheStopWaitsForADispatch()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorkerWithTwoSlots());
    var switching = switchingFrom480pTo1080p();
    var newcomer = registeredLadderSession();
    var otherDispatch = new AtomicReference<GatedDispatch>();
    streamSessions.beforeNextLookupOf(
        switching.getSessionId(), () -> otherDispatch.set(GatedDispatch.sending(listener)));

    try (var start = BoundedTask.start(() -> rig.lifecycle().startFirstListedVariant(newcomer))) {
      await()
          .atMost(BOUND)
          .until(() -> start.isBlockedEntering(WorkerSessions.class, "stopLeftVariant"));
      reportStartupFailed(worker, switching, "1080p");
      otherDispatch.get().release();
      start.await(BOUND);
    }

    assertThat(worker.commands()).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(workerSessions.isRunning(switching.getRegistration(), "480p")).isTrue();
    assertThat(workerSessions.isRunning(newcomer.getRegistration(), "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start no other job attempt and ask for the software encoder when the hardware encoder"
          + " fails while a relocation waits for a dispatch")
  void shouldStartNoOtherJobAttemptWhenTheHardwareEncoderFailsWhileARelocationWaitsForADispatch()
      throws Exception {
    var worker = ReportingWorker.connect(listener, hardwareWorker());
    var session = registeredLadderSession();
    rig.lifecycle().startFirstListedVariant(session);
    var spare = ReportingWorker.connect(listener, hardwareWorker());

    try (var otherDispatch = GatedDispatch.sending(listener);
        var request =
            BoundedTask.start(() ->
                rig.coordinator().deliver(session.getSessionId(), "480p", "480p/segment100.m4s"))) {
      await()
          .atMost(BOUND)
          .until(() -> request.isBlockedEntering(WorkerSessions.class, "stopVariant"));
      reportFailed(
          worker,
          attemptOf(session, "480p"),
          JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      otherDispatch.release();

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    assertThat(worker.commands()).filteredOn(HAS_START).hasSize(1);
    assertThat(spare.commands()).noneMatch(HAS_START);
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
        .containsExactly(
            RequestedVariantHardwareEncoderFailedEvent.builder()
                .streamSessionId(session.getSessionId())
                .variantLabel("480p")
                .build());
  }

  // The job attempt has stalled, and its worker is the only one with the hardware encoder.
  @Test
  @DisplayName(
      "Should answer the hardware failure when it arrives while recovery waits for the list of"
          + " eligible workers")
  void shouldAnswerTheHardwareFailureWhenItArrivesWhileRecoveryWaitsForTheEligibleWorkers()
      throws Exception {
    var worker = ReportingWorker.connect(listener, hardwareWorker());
    var session = registeredLadderSession();
    var lifecycle = rig.lifecycle();
    lifecycle.startFirstListedVariant(session);
    var request =
        lifecycle.prepareRequestedVariant(session.getSessionId(), "480p", "480p/segment0.m4s");
    lifecycle.recoverResolved(request);
    clock.advance(Duration.ofHours(1));

    try (var otherDispatch = GatedDispatch.sending(listener);
        var recovery = BoundedTask.start(() -> lifecycle.recoverResolved(request).result())) {
      await()
          .atMost(BOUND)
          .until(() -> recovery.isBlockedEntering(WorkerSessions.class, "eligibleWorkers"));
      worker.reportVideoEncoders(VideoEncodersChanged.getDefaultInstance());
      reportFailed(
          worker,
          attemptOf(session, "480p"),
          JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      otherDispatch.release();

      assertThat(recovery.await(BOUND)).isEqualTo(RecoveryResult.HARDWARE_ENCODER_FAILED);
    }
  }

  // The only worker has replaced 480p once since its last stored segment, so recovery has no other
  // worker to try. A handle that stays after the failure would keep 480p from starting again.
  @Test
  @DisplayName(
      "Should start the left variant again when it fails while the switch away from it waits for a"
          + " dispatch and the player switches back")
  void shouldStartTheLeftVariantAgainWhenItFailsWhileTheSwitchWaitsAndThePlayerSwitchesBack()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorkerWithTwoSlots());
    var session = playing480p();
    var sessionId = session.getSessionId();
    var lifecycle = rig.lifecycle();
    reportStartupFailed(worker, session, "480p");
    lifecycle.recoverResolved(
        lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment1.m4s"));
    assertThat(workerSessions.isRunning(session.getRegistration(), "480p")).isTrue();

    try (var otherDispatch = GatedDispatch.sending(listener);
        var switching =
            BoundedTask.start(() ->
                lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment1.m4s"))) {
      await().atMost(BOUND).until(switching::isBlockedOnAMonitor);
      reportStartupFailed(worker, session, "480p");
      otherDispatch.release();
      switching.await(BOUND);
    }

    var back = lifecycle.prepareRequestedVariant(sessionId, "480p", "480p/segment1.m4s");

    assertThat(lifecycle.recoverResolved(back).result()).isEqualTo(RecoveryResult.WAITING);
    assertThat(workerSessions.isRunning(session.getRegistration(), "480p")).isTrue();
  }

  // The failure frees a job slot, so no variant has to stop for the new viewer.
  @Test
  @DisplayName(
      "Should start a new viewer before the left variant's segment publication ends when the"
          + " requested variant has failed")
  void shouldStartANewViewerBeforeTheLeftVariantsPublicationEndsWhenTheRequestedVariantHasFailed()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorkerWithTwoSlots());
    var switching = switchingFrom480pTo1080p();
    var newcomer = registeredLadderSession();
    var left = startedJobs(worker).getFirst();
    worker.reportStarted(
        JobAttemptStarted.newBuilder()
            .setJobAttemptId(left.getJobAttemptId())
            .setEncoderBackend(SOFTWARE_ENCODER.getBackend())
            .build());
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    streamSessions.beforeNextLookupOf(
        switching.getSessionId(), () -> reportStartupFailed(worker, switching, "1080p"));

    try (var upload =
        BoundedTask.start(() -> worker.upload(worker.segmentOf(left, "segment0.m4s")))) {
      store.awaitPausedPublication();
      try (var start = BoundedTask.start(() -> rig.lifecycle().startFirstListedVariant(newcomer))) {
        start.await(BOUND);
        assertThat(upload.isDone()).as("the publication has ended").isFalse();
      } finally {
        store.releasePublication();
      }

      upload.await(BOUND);
    } finally {
      store.releasePublication();
    }

    assertThat(worker.commands()).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(workerSessions.isRunning(newcomer.getRegistration(), "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should not stop the left variant when the requested variant fails while the stop waits for"
          + " another command to be sent")
  void shouldNotStopTheLeftVariantWhenTheRequestedVariantFailsWhileTheStopWaitsForACommand()
      throws Exception {
    var transport = new YieldHoldingTransport();
    var worker = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 2), transport);
    var left = started(variantJob());
    var requested = started(variantOf(left, "1080p"));

    try (var yield =
        BoundedTask.start(() ->
            workerSessions.yieldToSeek(
                worker.executionTarget(), Set.of(), Duration.ofSeconds(5)))) {
      transport.awaitYield();
      try (var stop = BoundedTask.start(() -> workerSessions.stopLeftVariant(stopOf(left)))) {
        await().atMost(BOUND).until(stop::isBlockedOnAMonitor);
        reportFailed(
            worker,
            fromProto(requested.job().getJobAttemptId()),
            JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
        transport.releaseYield();

        assertThat(stop.await(BOUND)).isFalse();
      } finally {
        transport.releaseYield();
      }

      yield.await(BOUND);
    }

    assertThat(worker.commands()).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(workerSessions.isRunning(left.registration(), "720p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should not stop the left variant when the requested variant fails while the stop waits for"
          + " the left variant's segment publication")
  void shouldNotStopTheLeftVariantWhenTheRequestedVariantFailsWhileTheStopWaitsForAPublication()
      throws Exception {
    var worker = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 2));
    var left = started(variantJob());
    var requested = started(variantOf(left, "1080p"));
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);

    try (var upload =
        BoundedTask.start(() -> worker.upload(worker.segmentOf(left.job(), "segment0.m4s")))) {
      store.awaitPausedPublication();
      try (var stop = BoundedTask.start(() -> workerSessions.stopLeftVariant(stopOf(left)))) {
        await().atMost(BOUND).until(stop::isBlockedOnAMonitor);
        reportFailed(
            worker,
            fromProto(requested.job().getJobAttemptId()),
            JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
        store.releasePublication();

        assertThat(stop.await(BOUND)).isFalse();
      }

      upload.await(BOUND);
    } finally {
      store.releasePublication();
    }

    assertThat(worker.commands()).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(workerSessions.isRunning(left.registration(), "720p")).isTrue();
  }

  // Holds the send of a yield to a seek, and with it every later command to the worker.
  private static final class YieldHoldingTransport
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final CountDownLatch sending = new CountDownLatch(1);
    private final CountDownLatch maySend = new CountDownLatch(1);

    void awaitYield() throws InterruptedException {
      assertThat(sending.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }

    void releaseYield() {
      maySend.countDown();
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse command) {
      if (!command.hasYieldToSeek()) {
        return;
      }

      sending.countDown();
      try {
        assertThat(maySend.await(5, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public void onError(Throwable failure) {
      // The test reads the commands from the worker.
    }

    @Override
    public void onCompleted() {
      // The test reads the commands from the worker.
    }
  }

  private static List<VariantJob> startedJobs(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(HAS_START)
        .map(command -> command.getStartVariant().getJob())
        .toList();
  }

  private StreamSessionJob started(VariantJob job) {
    var dispatched = registered(job);
    assertThat(workerSessions.dispatch(dispatched, Optional.empty())).isPresent();
    return dispatched;
  }

  private static VariantJob variantOf(StreamSessionJob other, String variantLabel) {
    return variantJob().toBuilder()
        .setStreamSessionId(other.job().getStreamSessionId())
        .setVariant(VariantSpec.newBuilder().setVariantLabel(variantLabel))
        .build();
  }

  private static LeftVariantStop stopOf(StreamSessionJob left) {
    return LeftVariantStop.builder()
        .registration(left.registration())
        .leftLabel("720p")
        .attemptId(fromProto(left.job().getJobAttemptId()))
        .requestedLabel("1080p")
        .build();
  }

  private StreamSession playing480p() {
    var session = registeredLadderSession();
    var lifecycle = rig.lifecycle();
    lifecycle.startFirstListedVariant(session);
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(session.getSessionId(), "480p", "480p/segment0.m4s"));
    return session;
  }

  // The player received a segment of 480p and then asked for 1080p, so 480p is the left variant.
  private StreamSession switchingFrom480pTo1080p() {
    var session = playing480p();
    rig.lifecycle().prepareRequestedVariant(session.getSessionId(), "1080p", "1080p/segment1.m4s");
    assertThat(workerSessions.isRunning(session.getRegistration(), "480p")).isTrue();
    assertThat(workerSessions.isRunning(session.getRegistration(), "1080p")).isTrue();
    return session;
  }

  private StreamSession registeredLadderSession() {
    var session = defaultLadderSessionBuilder().build();
    streamSessions.save(session);
    return session;
  }

  private static UUID attemptOf(StreamSession session, String variantLabel) {
    return session.getVariantHandle(variantLabel).orElseThrow().attemptId();
  }

  private static void reportStartupFailed(
      ReportingWorker worker, StreamSession session, String variantLabel) {
    reportFailed(
        worker,
        attemptOf(session, variantLabel),
        JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
  }

  private static void reportFailed(
      ReportingWorker worker, UUID jobAttemptId, JobAttemptFailure failure) {
    worker.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(toProto(jobAttemptId))
            .setFailure(failure)
            .build());
  }

  private static WorkerRegistration softwareWorkerWithTwoSlots() {
    return registration(UUID.randomUUID(), SOFTWARE_ENCODER).toBuilder()
        .setAvailableSlots(2)
        .build();
  }

  private static WorkerRegistration hardwareWorker() {
    return registration(
        UUID.randomUUID(), keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
  }
}
