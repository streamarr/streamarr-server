package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse.CommandCase;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// Another stream session's dispatch holds the monitor of the worker sessions. A request for which
// nothing starts or stops passes it, and every other request decides again when it has the monitor.
@Tag("UnitTest")
@DisplayName("Requests During Another Dispatch Tests")
class RequestsDuringAnotherDispatchTest {

  private static final Predicate<EstablishWorkerSessionResponse> HAS_START =
      EstablishWorkerSessionResponse::hasStartVariant;

  private static final WorkerVerifiedVideoEncoder SOFTWARE_ENCODER =
      softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264");

  // Well inside the five seconds for which the other dispatch waits.
  private static final Duration BOUND = Duration.ofSeconds(2);

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final MutableClock clock = new MutableClock();
  private final FakeSegmentStore store = new FakeSegmentStore();
  private final InProcessListener listener =
      InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
  private final WorkerSessions workerSessions = listener.sessions();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final StreamingRigFixture.StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(workerSessions, SOURCE_NAMESPACE_ID, Path.of("/media")))
          .segmentStore(store)
          .properties(StreamingProperties.builder().build())
          .runtimeRegistry(streamSessions)
          .heldRequests(workerSessions.heldSegmentRequests())
          .eventPublisher(events)
          .clock(clock)
          .build();
  private final ProducerLifecycleService lifecycle = rig.lifecycle();

  @Test
  @DisplayName(
      "Should deliver a segment as soon as it is stored when another stream session's dispatch is"
          + " still being sent")
  void shouldDeliverASegmentAsSoonAsItIsStoredWhenAnotherDispatchIsStillBeingSent()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorker(1));
    var session = watching480p();
    var job = startedJobs(worker).getFirst();
    reportStarted(worker, job);

    try (var otherDispatch = GatedDispatch.sending(listener);
        var request =
            BoundedTask.start(() ->
                rig.coordinator()
                    .deliver(session.getRegistration(), "480p", "480p/segment0.m4s"))) {
      await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
      worker.upload(worker.segmentOf(job, "segment0.m4s"));

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(otherDispatch.isSending()).isTrue();
      otherDispatch.release();
    }
  }

  @Test
  @DisplayName(
      "Should keep a request waiting for its running variant when the end of another stream session"
          + " waits for a worker's stream to take its stop")
  void shouldKeepARequestWaitingWhenTheEndOfAnotherStreamSessionWaitsForAWorker() throws Exception {
    var stream = new ParkedWorkerStream(EstablishWorkerSessionResponse::hasStopVariant);
    var worker = ReportingWorker.connect(listener, softwareWorker(2), stream);
    var ending = watching480p();
    reportStarted(worker, startedJobs(worker).getFirst());
    var session = watching480p();
    var request =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment0.m4s");

    try (var end =
        BoundedTask.start(
            () -> workerSessions.stopStreamSessionAndForgetFailures(ending.getRegistration()))) {
      try {
        stream.awaitParked(BOUND);
        var recovery = BoundedTask.start(() -> lifecycle.recoverResolved(request).result());

        assertThat(recovery.await(BOUND)).isEqualTo(RecoveryResult.WAITING);
        assertThat(end.isDone()).isFalse();
      } finally {
        stream.release();
      }

      end.await(BOUND);
    }
  }

  @Test
  @DisplayName(
      "Should send a worker its pause commands when another stream session's dispatch is still"
          + " being sent")
  void shouldSendAWorkerItsPauseCommandsWhenAnotherDispatchIsStillBeingSent() throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorker(1));
    var target = worker.executionTarget();
    var jobAttemptId = UUID.randomUUID();

    try (var otherDispatch = GatedDispatch.sending(listener)) {
      BoundedTask.runWithin(
          BOUND,
          () -> {
            workerSessions.yieldToSeek(target, Set.of(jobAttemptId), Duration.ofSeconds(3));
            workerSessions.holdBack(target, Map.of(jobAttemptId, Duration.ofSeconds(3)));
          });

      assertThat(worker.commands())
          .extracting(EstablishWorkerSessionResponse::getCommandCase)
          .endsWith(CommandCase.YIELD_TO_SEEK, CommandCase.HOLD_BACK);
      assertThat(otherDispatch.isSending()).isTrue();
      otherDispatch.release();
    }
  }

  // While a suspension waits, it holds the session mutex that the player's next request needs.
  @Test
  @DisplayName(
      "Should suspend a direct play at once when the end of another stream session waits for a"
          + " worker's stream to take its stop")
  void shouldSuspendADirectPlayAtOnceWhenTheEndOfAnotherStreamSessionWaitsForAWorker()
      throws Exception {
    var stream = new ParkedWorkerStream(EstablishWorkerSessionResponse::hasStopVariant);
    var worker = ReportingWorker.connect(listener, softwareWorker(1), stream);
    var ending = watching480p();
    reportStarted(worker, startedJobs(worker).getFirst());
    var directPlay = directPlaySessionBuilder().build();
    streamSessions.register(directPlay);

    try (var end =
        BoundedTask.start(
            () -> workerSessions.stopStreamSessionAndForgetFailures(ending.getRegistration()))) {
      try {
        stream.awaitParked(BOUND);
        var suspension =
            BoundedTask.start(() ->
                lifecycle.suspendIfLastAccessedBefore(directPlay.getRegistration(), Instant.MAX));

        assertThat(suspension.await(BOUND)).isTrue();
        assertThat(end.isDone()).isFalse();
      } finally {
        stream.release();
      }

      end.await(BOUND);
    }
  }

  @Test
  @DisplayName(
      "Should end the request for a running variant when another variant of the stream session"
          + " failed for good")
  void shouldEndTheRequestForARunningVariantWhenAnotherVariantFailedForGood() {
    var worker = ReportingWorker.connect(listener, softwareWorker(2));
    var session = switchingFrom480pTo1080p();
    reportFailed(worker, attemptOf(session, "1080p"), JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
    var back =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment1.m4s");
    assertThat(isRunning(session, "480p")).isTrue();

    assertThat(lifecycle.recoverResolved(back).result())
        .isEqualTo(RecoveryResult.FAILED_TERMINALLY);
  }

  // The report of the failure and the dispatch of the replacement can pass each other.
  @Test
  @DisplayName(
      "Should answer the hardware failure when another job attempt of the variant already runs")
  void shouldAnswerTheHardwareFailureWhenAnotherJobAttemptOfTheVariantAlreadyRuns() {
    var worker = ReportingWorker.connect(listener, hardwareWorker());
    var session = watching480p();
    var request =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment0.m4s");
    var failed = startedJobs(worker).getFirst();
    reportFailed(worker, attemptOf(session, "480p"), JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
    var replacement = failed.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(
            workerSessions.dispatch(
                new StreamSessionJob(session.getRegistration(), replacement), Optional.empty()))
        .isPresent();
    assertThat(isRunning(session, "480p")).isTrue();

    assertThat(lifecycle.recoverResolved(request).result())
        .isEqualTo(RecoveryResult.HARDWARE_ENCODER_FAILED);
  }

  // Recovery looks at the segment store before and after it reads the known failure. Once the
  // worker reported it, every worker refuses the job attempt for the seek.
  @ParameterizedTest(name = "at look {0}")
  @ValueSource(ints = {1, 2, 3, 4})
  @DisplayName("Should answer the final failure when its report arrives while a seek recovers")
  void shouldAnswerTheFinalFailureWhenItsReportArrivesWhileASeekRecovers(int look) {
    var worker = ReportingWorker.connect(listener, softwareWorker(1));
    var session = watching480p();
    store.acceptSegmentsOf(session.getRegistration());
    var seek =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment100.m4s");
    var attempt = attemptOf(session, "480p");
    var reported = new AtomicBoolean();
    atLook(
        look,
        () -> {
          reportFailed(worker, attempt, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
          reported.set(true);
        });

    var recovery = lifecycle.recoverResolved(seek);

    assertThat(reported).isTrue();
    assertThat(recovery.result()).isEqualTo(RecoveryResult.FAILED_TERMINALLY);
  }

  // The two variants take both job slots, so the new viewer's start looks for a left variant.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant when its requested variant fails while a"
          + " new viewer waits for a dispatch")
  void shouldKeepTheLeftVariantWhenTheRequestedVariantFailsWhileANewViewerWaitsForADispatch()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorker(2));
    var switching = switchingFrom480pTo1080p();
    var newcomer = registeredLadderSession();
    var otherDispatch = new AtomicReference<GatedDispatch>();
    streamSessions.beforeNextLookupOf(
        switching.getStreamSessionId(), () -> otherDispatch.set(GatedDispatch.sending(listener)));

    actWhileTheStartWaits(
        newcomer, otherDispatch, () -> reportStartupFailed(worker, switching, "1080p"));

    assertThat(worker.commands()).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(isRunning(switching, "480p")).isTrue();
    assertThat(isRunning(newcomer, "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when the starting stream session ends while"
          + " it waits for a dispatch")
  void shouldKeepTheLeftVariantWhenTheStartingStreamSessionEndsWhileItWaitsForADispatch()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorker(2));
    var switching = switchingFrom480pTo1080p();
    var newcomer = registeredLadderSession();
    var otherDispatch = new AtomicReference<GatedDispatch>();
    streamSessions.beforeNextLookupOf(
        switching.getStreamSessionId(), () -> otherDispatch.set(GatedDispatch.sending(listener)));

    try (var start =
        BoundedTask.start(
            () -> lifecycle.startListedVariant(newcomer, firstListedVariant(newcomer)))) {
      await().atMost(BOUND).until(start::isBlockedOnAMonitor);
      streamSessions.remove(newcomer.getRegistration());
      otherDispatch.get().release();

      assertThatThrownBy(() -> start.await(BOUND)).isInstanceOf(SessionNotFoundException.class);
    }

    assertThat(worker.commands()).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(isRunning(switching, "480p")).isTrue();
  }

  // Each stream session runs its left variant on one worker and its requested one on another.
  @Test
  @DisplayName(
      "Should stop the left variant of the second stream session when the worker of the first left"
          + " variant disconnects while a new viewer waits for a dispatch")
  void shouldStopTheSecondLeftVariantWhenTheWorkerOfTheFirstDisconnectsDuringTheWait()
      throws Exception {
    var firstLeftWorker = ReportingWorker.connect(listener, softwareWorker(1));
    var first = switchingAcrossWorkers();
    var secondLeftWorker = ReportingWorker.connect(listener, softwareWorker(1));
    var second = switchingAcrossWorkers();
    var newcomer = registeredLadderSession();
    var otherDispatch = new AtomicReference<GatedDispatch>();
    var examined = new AtomicReference<ReportingWorker>();
    Map.of(first, firstLeftWorker, second, secondLeftWorker)
        .forEach((session, worker) ->
            streamSessions.beforeNextLookupOf(
                session.getStreamSessionId(),
                () -> {
                  if (examined.compareAndSet(null, worker)) {
                    otherDispatch.set(GatedDispatch.sending(listener));
                  }
                }));

    actWhileTheStartWaits(newcomer, otherDispatch, () -> examined.get().disconnect());

    assertThat(isRunning(newcomer, "480p")).isTrue();
    assertThat(isRunning(first, "1080p")).isTrue();
    assertThat(isRunning(second, "1080p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start no other job attempt and ask for the software encoder when the hardware encoder"
          + " fails while a relocation waits for a dispatch")
  void shouldStartNoOtherJobAttemptWhenTheHardwareEncoderFailsWhileARelocationWaitsForADispatch()
      throws Exception {
    var worker = ReportingWorker.connect(listener, hardwareWorker());
    var session = watching480p();
    var spare = ReportingWorker.connect(listener, hardwareWorker());

    try (var otherDispatch = GatedDispatch.sending(listener);
        var request =
            BoundedTask.start(() ->
                rig.coordinator()
                    .deliver(session.getRegistration(), "480p", "480p/segment100.m4s"))) {
      await().atMost(BOUND).until(request::isBlockedOnAMonitor);
      reportFailed(worker, attemptOf(session, "480p"), JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      otherDispatch.release();

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    assertThat(worker.commands()).filteredOn(HAS_START).hasSize(1);
    assertThat(spare.commands()).noneMatch(HAS_START);
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
        .containsExactly(
            RequestedVariantHardwareEncoderFailedEvent.builder()
                .registration(session.getRegistration())
                .variantLabel("480p")
                .build());
  }

  // The job attempt has stalled, and its worker is the only one with the hardware encoder.
  @Test
  @DisplayName(
      "Should answer the hardware failure when it arrives while the recovery of a stalled variant"
          + " waits for a dispatch")
  void shouldAnswerTheHardwareFailureWhenItArrivesWhileAStalledVariantsRecoveryWaits()
      throws Exception {
    var worker = ReportingWorker.connect(listener, hardwareWorker());
    var session = watching480p();
    var request =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment0.m4s");
    lifecycle.recoverResolved(request);
    clock.advance(Duration.ofHours(1));

    try (var otherDispatch = GatedDispatch.sending(listener);
        var recovery = BoundedTask.start(() -> lifecycle.recoverResolved(request).result())) {
      await().atMost(BOUND).until(recovery::isBlockedOnAMonitor);
      worker.reportVideoEncoders(VideoEncodersChanged.getDefaultInstance());
      reportFailed(worker, attemptOf(session, "480p"), JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      otherDispatch.release();

      assertThat(recovery.await(BOUND)).isEqualTo(RecoveryResult.HARDWARE_ENCODER_FAILED);
    }
  }

  @Test
  @DisplayName(
      "Should start the left variant again when it fails while the switch away from it waits for a"
          + " dispatch and the player switches back")
  void shouldStartTheLeftVariantAgainWhenItFailsWhileTheSwitchWaitsAndThePlayerSwitchesBack()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorker(2));
    var session = playing480pOnItsLastAttempt(worker);

    failDuringTheSwitchTo1080p(worker, session);

    assertThatTheSwitchBackStarts480p(session);
  }

  // 1080p already runs for its initialization segment, so its media segment stops 720p.
  @Test
  @DisplayName(
      "Should start a variant again when it fails while the switch to a running variant waits to"
          + " stop a third one")
  void shouldStartAVariantAgainWhenItFailsWhileTheSwitchToARunningVariantWaitsToStopAThird()
      throws Exception {
    var worker = ReportingWorker.connect(listener, softwareWorker(3));
    var session = playing480pOnItsLastAttempt(worker);
    var registration = session.getRegistration();
    lifecycle.prepareRequestedVariant(registration, "720p", "720p/segment1.m4s");
    lifecycle.prepareRequestedVariant(registration, "1080p", "1080p/init.mp4");
    assertThat(List.of("480p", "720p", "1080p")).allMatch(label -> isRunning(session, label));

    failDuringTheSwitchTo1080p(worker, session);

    assertThatTheSwitchBackStarts480p(session);
  }

  // While the first request looks for room, a second one starts 480p on a new worker. The first
  // request then finds that job attempt running, after its own stop made room on the full worker.
  @Test
  @DisplayName(
      "Should start on the worker where a stop made room when the worker that took over refuses the"
          + " job attempt as full too")
  void shouldStartOnTheWorkerWhereAStopMadeRoomWhenTheWorkerThatTookOverRefusesAsFullToo() {
    var full = ReportingWorker.connect(listener, softwareWorker(3));
    var switching = switchingFrom480pTo1080p();
    var session = watching480p();
    var request =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment0.m4s");
    reportFailed(full, attemptOf(session, "480p"), JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
    var tookOver = new AtomicReference<ReportingWorker>();
    streamSessions.beforeNextLookupOf(
        switching.getStreamSessionId(),
        () -> {
          tookOver.set(ReportingWorker.connect(listener, softwareWorker(1)));
          recoverOnAnotherThread(session);
        });

    assertThat(lifecycle.recoverResolved(request).result()).isEqualTo(RecoveryResult.WAITING);
    assertThat(isRunning(switching, "480p")).isFalse();
    assertThat(workerOf(session, "480p")).contains(tookOver.get().executionTarget());
    reportFailed(
        tookOver.get(), attemptOf(session, "480p"), JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);

    assertThat(lifecycle.recoverResolved(request).result()).isEqualTo(RecoveryResult.WAITING);
    assertThat(workerOf(session, "480p")).contains(full.executionTarget());
  }

  // A start that waits for the monitor ignores an interrupt, so the dispatch always ends first.
  private void actWhileTheStartWaits(
      StreamSession newcomer,
      AtomicReference<GatedDispatch> otherDispatch,
      BoundedTask.Action action)
      throws Exception {
    try (var start =
        BoundedTask.start(
            () -> lifecycle.startListedVariant(newcomer, firstListedVariant(newcomer)))) {
      try {
        await()
            .atMost(BOUND)
            .until(() -> otherDispatch.get() != null && start.isBlockedOnAMonitor());
        action.run();
        otherDispatch.get().release();
        start.await(BOUND);
      } finally {
        Optional.ofNullable(otherDispatch.get()).ifPresent(GatedDispatch::close);
      }
    }
  }

  private void recoverOnAnotherThread(StreamSession session) {
    try (var recovery =
        BoundedTask.start(() ->
            lifecycle.recoverResolved(
                lifecycle.prepareRequestedVariant(
                    session.getRegistration(), "480p", "480p/segment0.m4s")))) {
      recovery.await(BOUND);
    } catch (Exception e) {
      throw new AssertionError("The recovery on another thread failed", e);
    }
  }

  private Optional<ExecutionTargetId> workerOf(StreamSession session, String variantLabel) {
    return workerSessions.runningExecutionTarget(session.getRegistration(), variantLabel);
  }

  private void failDuringTheSwitchTo1080p(ReportingWorker worker, StreamSession session)
      throws Exception {
    try (var otherDispatch = GatedDispatch.sending(listener);
        var switching =
            BoundedTask.start(() ->
                lifecycle.prepareRequestedVariant(
                    session.getRegistration(), "1080p", "1080p/segment1.m4s"))) {
      await().atMost(BOUND).until(switching::isBlockedOnAMonitor);
      reportStartupFailed(worker, session, "480p");
      otherDispatch.release();
      switching.await(BOUND);
    }
  }

  private void assertThatTheSwitchBackStarts480p(StreamSession session) {
    var back =
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment1.m4s");

    assertThat(lifecycle.recoverResolved(back).result()).isEqualTo(RecoveryResult.WAITING);
    assertThat(isRunning(session, "480p")).isTrue();
  }

  private boolean isRunning(StreamSession session, String variantLabel) {
    return workerSessions.isRunning(session.getRegistration(), variantLabel);
  }

  private static List<VariantJob> startedJobs(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(HAS_START)
        .map(command -> command.getStartVariant().getJob())
        .toList();
  }

  private StreamSession registeredLadderSession() {
    var session = defaultLadderSessionBuilder().build();
    streamSessions.register(session);
    return session;
  }

  private StreamSession watching480p() {
    var session = registeredLadderSession();
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private StreamSession playing480p() {
    var session = watching480p();
    lifecycle.completeVariantSwitch(
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment0.m4s"));
    return session;
  }

  // The only worker replaces 480p once and stores nothing after that, so recovery has no other
  // worker to try. A handle that stays after another failure would keep 480p from starting again.
  private StreamSession playing480pOnItsLastAttempt(ReportingWorker worker) {
    var session = playing480p();
    reportStartupFailed(worker, session, "480p");
    lifecycle.recoverResolved(
        lifecycle.prepareRequestedVariant(session.getRegistration(), "480p", "480p/segment1.m4s"));
    assertThat(isRunning(session, "480p")).isTrue();
    return session;
  }

  // The player received a segment of 480p and then asked for 1080p, so 480p is the left variant.
  private StreamSession switchingFrom480pTo1080p() {
    var session = playing480p();
    requestSwitchTo1080p(session);
    return session;
  }

  private StreamSession switchingAcrossWorkers() {
    var session = playing480p();
    ReportingWorker.connect(listener, softwareWorker(1));
    requestSwitchTo1080p(session);
    return session;
  }

  private void requestSwitchTo1080p(StreamSession session) {
    lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment1.m4s");
    assertThat(isRunning(session, "480p")).isTrue();
    assertThat(isRunning(session, "1080p")).isTrue();
  }

  private static UUID attemptOf(StreamSession session, String variantLabel) {
    return session.getVariantHandle(variantLabel).orElseThrow().attemptId();
  }

  private static void reportStarted(ReportingWorker worker, VariantJob job) {
    worker.reportStarted(
        JobAttemptStarted.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setEncoderBackend(SOFTWARE_ENCODER.getBackend())
            .build());
  }

  private static void reportStartupFailed(
      ReportingWorker worker, StreamSession session, String variantLabel) {
    reportFailed(worker, attemptOf(session, variantLabel), JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
  }

  private void atLook(int look, Runnable action) {
    store.duringNextRead(look == 1 ? action : () -> atLook(look - 1, action));
  }

  private static void reportFailed(
      ReportingWorker worker, UUID jobAttemptId, JobAttemptFailure failure) {
    worker.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(toProto(jobAttemptId))
            .setFailure(failure)
            .build());
  }

  private static WorkerRegistration softwareWorker(int slots) {
    return registration(UUID.randomUUID(), SOFTWARE_ENCODER).toBuilder()
        .setAvailableSlots(slots)
        .build();
  }

  private static WorkerRegistration hardwareWorker() {
    return registration(
        UUID.randomUUID(), keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
  }
}
