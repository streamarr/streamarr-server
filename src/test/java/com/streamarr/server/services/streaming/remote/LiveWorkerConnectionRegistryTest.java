package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.hardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.softwareEncoderAskedFor;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.svtAv1Encoder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_HLG;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_HLG;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.DurationOrBuilder;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.remote.Av1EncodeCase.Picture;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.GatedDispatchObserver;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.AudioChannelLayout;
import com.streamarr.transcode.v1.AudioDecision;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.AudioMode;
import com.streamarr.transcode.v1.AudioRendition;
import com.streamarr.transcode.v1.AudioRenditions;
import com.streamarr.transcode.v1.BitstreamRewrite;
import com.streamarr.transcode.v1.CompatibleBase;
import com.streamarr.transcode.v1.ContentLightLevel;
import com.streamarr.transcode.v1.DolbyVisionAbsent;
import com.streamarr.transcode.v1.DolbyVisionOutput;
import com.streamarr.transcode.v1.DolbyVisionPresent;
import com.streamarr.transcode.v1.DolbyVisionSampleEntry;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse.CommandCase;
import com.streamarr.transcode.v1.HeldBackJobAttempt;
import com.streamarr.transcode.v1.HoldBackCommand;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptProgress;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.MasteringDisplayColorVolume;
import com.streamarr.transcode.v1.Presence;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoCopyFeature;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoDynamicRange;
import com.streamarr.transcode.v1.VideoEncodeFeature;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import com.streamarr.transcode.v1.YieldToSeekCommand;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Live Worker Connection Registry Tests")
class LiveWorkerConnectionRegistryTest {

  private static final UUID WORKER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID SOURCE_NAMESPACE_ID =
      UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

  @Test
  @DisplayName("Should wake the requests held on a variant when a segment of it is published")
  void shouldWakeRequestsHeldOnVariantWhenSegmentOfItIsPublished() throws Exception {
    var held = HeldVariant.dispatch();
    var upload =
        held.uploadToItsBytes(SegmentNames.mediaSegmentName(0), () -> SegmentPublication.PUBLISHED);

    try (var wake = held.nextWake()) {
      assertThat(upload.complete().isOk()).isTrue();

      assertThat(wake.await(Duration.ZERO)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should wake the requests held on a variant when its job attempt's initialization segment is refused")
  void shouldWakeRequestsHeldOnVariantWhenItsJobAttemptsInitializationSegmentIsRefused()
      throws Exception {
    var held = HeldVariant.dispatch();
    var upload =
        held.uploadToItsBytes(
            SegmentNames.INITIALIZATION_SEGMENT_NAME,
            () -> SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS);

    try (var wake = held.nextWake()) {
      assertThat(upload.complete().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);

      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(held.isRunning()).isFalse();
    }
  }

  // A held request re-checks its stall deadline and its stream session's access on each pass, so
  // progress on a long merged segment must start a pass before the deadline or idle timeout.
  @Test
  @DisplayName("Should wake the requests held on a variant when its job attempt reports progress")
  void shouldWakeRequestsHeldOnVariantWhenItsJobAttemptReportsProgress() throws Exception {
    var held = HeldVariant.dispatch();

    try (var wake = held.nextWake()) {
      held.worker()
          .reportProgress(
              JobAttemptProgress.newBuilder()
                  .setJobAttemptId(held.job().getJobAttemptId())
                  .build());

      assertThat(wake.await(Duration.ZERO)).isTrue();
    }
  }

  // A woken request takes the session lock and measures the stall deadline at once, so the
  // progress must reach the stall clock before the wake releases the request.
  @Test
  @DisplayName(
      "Should publish a job attempt's progress before it wakes the requests held on"
          + " its variant when its worker reports progress")
  void
      shouldPublishAJobAttemptsProgressBeforeItWakesTheRequestsHeldOnItsVariantWhenItsWorkerReportsProgress() {
    var job = variantJob();
    var wake = new AtomicReference<HeldSegmentRequests.Wake>();
    var wokenAtPublish = new ArrayList<Boolean>();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .eventPublisher(event -> {
                  if (event instanceof JobAttemptProgressedEvent) {
                    wokenAtPublish.add(hasFired(wake.get()));
                  }
                }));
    var sessions = listener.sessions();
    wake.set(
        sessions
            .heldSegmentRequests()
            .nextWake(
                reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel()));
    var worker = ReportingWorker.connect(listener, registration());
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    worker.reportProgress(
        JobAttemptProgress.newBuilder().setJobAttemptId(job.getJobAttemptId()).build());

    assertThat(wokenAtPublish).containsExactly(false);
  }

  private static boolean hasFired(HeldSegmentRequests.Wake wake) {
    try {
      return wake.await(Duration.ZERO);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Test
  @DisplayName(
      "Should leave the requests held on a variant waiting when an upload from another worker session is refused")
  void shouldLeaveRequestsHeldOnVariantWaitingWhenUploadFromAnotherWorkerSessionIsRefused()
      throws Exception {
    var held = HeldVariant.dispatch();
    var worker = held.worker();
    var otherSessionUpload =
        worker
            .segmentOf(held.job(), SegmentNames.mediaSegmentName(0))
            .setWorkerSessionId(toProto(UUID.randomUUID()));

    try (var wake = held.nextWake()) {
      var outcome = worker.upload(otherSessionUpload);

      assertThat(outcome.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(wake.await(Duration.ZERO)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should wake the requests held on a variant when its job attempt ends and no"
          + " longer runs")
  void shouldWakeRequestsHeldOnVariantWhenItsJobAttemptEndsAndNoLongerRuns() throws Exception {
    var held = HeldVariant.dispatch();

    try (var wake = held.nextWake()) {
      held.worker().reportStopped(held.job().getJobAttemptId());

      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(held.isRunning()).isFalse();
    }
  }

  @Test
  @DisplayName("Should leave the replacement's slot and waiters alone when a stop arrives twice")
  void shouldLeaveTheReplacementsSlotAndWaitersAloneWhenAStopArrivesTwice() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var held = sessions.heldSegmentRequests();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(
        listener, registration(WORKER_ID, libx264Encoder()), collecting(responses));
    var first = encodeJob("h264");
    var sessionId = fromProto(first.getStreamSessionId());
    var label = first.getVariant().getVariantLabel();
    assertThat(sessions.dispatch(registered(first), Optional.empty())).isPresent();
    var firstId = fromProto(first.getJobAttemptId());
    assertThat(sessions.stopVariant(reg(sessionId), label, firstId)).isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    var replacement = first.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(sessions.dispatch(registered(replacement), Optional.empty())).isPresent();

    try (var wake = held.nextWake(reg(sessionId), label)) {
      assertThat(sessions.stopVariant(reg(sessionId), label, firstId)).isFalse();
      var replacementId = fromProto(replacement.getJobAttemptId());
      assertThat(sessions.stopVariant(reg(UUID.randomUUID()), label, replacementId)).isFalse();
      assertThat(sessions.stopVariant(reg(sessionId), "480p", replacementId)).isFalse();

      assertThat(wake.await(Duration.ZERO)).isFalse();
      assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
      assertThat(sessions.isRunning(reg(sessionId), label)).isTrue();
      assertThat(responses.stream().filter(EstablishWorkerSessionResponse::hasStopVariant))
          .extracting(response -> response.getStopVariant().getJobAttemptId())
          .containsExactly(first.getJobAttemptId());
    }
  }

  @Test
  @DisplayName(
      "Should keep checking the pending encoder when a stop names the wrong owner or attempt")
  void shouldKeepCheckingThePendingEncoderWhenAStopNamesTheWrongOwnerOrAttempt() {
    var encode = RunningEncode.dispatch();
    var sessions = encode.sessions();
    var job = encode.job();
    var sessionId = fromProto(job.getStreamSessionId());
    var label = job.getVariant().getVariantLabel();
    var attemptId = fromProto(job.getJobAttemptId());

    assertThat(sessions.stopVariant(reg(UUID.randomUUID()), label, attemptId)).isFalse();
    assertThat(sessions.stopVariant(reg(sessionId), "480p", attemptId)).isFalse();
    assertThat(sessions.stopVariant(reg(sessionId), label, UUID.randomUUID())).isFalse();

    assertThat(encode.isRunning()).isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    encode.worker().reportStarted(nvencStarted(job.getJobAttemptId()));
    assertThat(encode.isRunning()).isFalse();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName("Should keep the new copy running when a late stop follows a worker reconnect")
  void shouldKeepTheNewCopyRunningWhenALateStopFollowsAWorkerReconnect() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration());
    var first = remuxJob();
    var sessionId = fromProto(first.getStreamSessionId());
    var label = first.getVariant().getVariantLabel();
    assertThat(sessions.dispatch(registered(first), Optional.empty())).isPresent();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(listener, registration(), collecting(responses));
    var replacement = first.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(sessions.dispatch(registered(replacement), Optional.empty())).isPresent();

    assertThat(sessions.stopVariant(reg(sessionId), label, fromProto(first.getJobAttemptId())))
        .isFalse();

    assertThat(sessions.isRunning(reg(sessionId), label)).isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    assertThat(responses).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(
            sessions.stopVariant(reg(sessionId), label, fromProto(replacement.getJobAttemptId())))
        .isTrue();
    assertThat(responses.getLast().getStopVariant().getJobAttemptId())
        .isEqualTo(replacement.getJobAttemptId());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName("Should wake the requests held on a variant when the server stops its job attempt")
  void shouldWakeRequestsHeldOnVariantWhenServerStopsItsJobAttempt() throws Exception {
    var held = HeldVariant.dispatch();

    try (var wake = held.nextWake()) {
      held.sessions()
          .stopVariant(
              reg(held.sessionId()),
              held.job().getVariant().getVariantLabel(),
              fromProto(held.job().getJobAttemptId()));

      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(held.isRunning()).isFalse();
    }
  }

  @Test
  @DisplayName("Should wake the requests held on a variant when its worker disconnects")
  void shouldWakeRequestsHeldOnVariantWhenItsWorkerDisconnects() throws Exception {
    var held = HeldVariant.dispatch();

    try (var wake = held.nextWake()) {
      held.worker().disconnect();

      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(held.isRunning()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should name the worker that runs a variant's job attempt, and no worker when"
          + " the job attempt stops")
  void shouldNameTheWorkerThatRunsAVariantsJobAttemptAndNoWorkerWhenTheJobAttemptStops() {
    var held = HeldVariant.dispatch();
    var variantLabel = held.job().getVariant().getVariantLabel();
    var runningTarget = held.sessions().runningExecutionTarget(reg(held.sessionId()), variantLabel);

    held.sessions()
        .stopVariant(reg(held.sessionId()), variantLabel, fromProto(held.job().getJobAttemptId()));

    assertThat(runningTarget).contains(held.worker().executionTarget());
    assertThat(held.sessions().runningExecutionTarget(reg(held.sessionId()), variantLabel))
        .isEmpty();
  }

  // A variant job running on a registered worker, whose segment store publishes as scripted.
  @Builder
  private record HeldVariant(
      WorkerSessions sessions, ScriptedSegmentStore store, ReportingWorker worker, VariantJob job) {

    private static HeldVariant dispatch() {
      var store = new ScriptedSegmentStore();
      var listener =
          InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
      var sessions = listener.sessions();
      var worker = ReportingWorker.connect(listener, registration());
      var job = variantJob();
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
      return HeldVariant.builder().sessions(sessions).store(store).worker(worker).job(job).build();
    }

    private UUID sessionId() {
      return fromProto(job.getStreamSessionId());
    }

    private HeldSegmentRequests.Wake nextWake() {
      return sessions
          .heldSegmentRequests()
          .nextWake(reg(sessionId()), job.getVariant().getVariantLabel());
    }

    private boolean isRunning() {
      return sessions.isRunning(reg(sessionId()), job.getVariant().getVariantLabel());
    }

    // The upload's bytes count as progress and wake the held requests, so a test takes the wake
    // that the publication fires once the bytes have arrived.
    private ReportingWorker.SegmentUpload uploadToItsBytes(
        String segmentName, Supplier<SegmentPublication> publication) {
      store.publishNextAs(publication);
      var upload = worker.startUpload(worker.segmentOf(job, segmentName));
      upload.sendData();
      assertThat(upload.isEnded()).isFalse();
      return upload;
    }
  }

  @Test
  @DisplayName("Should send seek and hold commands to the worker when it is publishing a segment")
  void shouldSendSeekAndHoldCommandsToTheWorkerWhenItIsPublishingASegment() throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var worker = ReportingWorker.connect(listener, registration(), collecting(responses));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var target = worker.executionTarget();
    var attempt = fromProto(job.getJobAttemptId());
    var publishing = new CountDownLatch(1);
    var release = new Semaphore(0);
    store.publishNextAs(() -> {
      publishing.countDown();
      release.acquireUninterruptibly();
      return SegmentPublication.PUBLISHED;
    });

    try (var upload =
        BoundedTask.start(
            () -> worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0))))) {
      try {
        assertThat(publishing.await(5, TimeUnit.SECONDS)).isTrue();
        BoundedTask.runWithin(
            Duration.ofSeconds(5),
            () -> {
              sessions.yieldToSeek(target, Set.of(attempt), Duration.ofSeconds(3));
              sessions.holdBack(target, Map.of(attempt, Duration.ofSeconds(3)));
            });

        assertThat(responses)
            .extracting(EstablishWorkerSessionResponse::getCommandCase)
            .containsExactly(
                CommandCase.SESSION_ACCEPTED,
                CommandCase.START_VARIANT,
                CommandCase.YIELD_TO_SEEK,
                CommandCase.HOLD_BACK);
      } finally {
        release.release();
      }

      assertThat(upload.await(Duration.ofSeconds(5)).isOk()).isTrue();
    }
  }

  @ParameterizedTest(name = "with {0} job slots on each worker")
  @ValueSource(ints = {1, 2})
  @DisplayName("Should send a job attempt only once when two workers compete for its assignment")
  void shouldSendAJobAttemptOnlyOnceWhenTwoWorkersCompeteForItsAssignment(int jobSlots)
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new GatedDispatchObserver();
    var first = ReportingWorker.connect(listener, registration(WORKER_ID, jobSlots), observer);
    var spare = UUID.randomUUID();
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var second =
        ReportingWorker.connect(listener, registration(spare, jobSlots), collecting(responses));
    var target = first.executionTarget();
    var other = second.executionTarget();
    var job = variantJob();

    try (var sending =
            BoundedTask.start(
                () -> sessions.dispatchTo(target, registered(job), Optional.empty()));
        var competing =
            BoundedTask.start(() -> {
              assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
              return sessions.dispatchTo(other, registered(job), Optional.empty());
            })) {
      try {
        assertThat(competing.await(Duration.ofSeconds(3)))
            .isEqualTo(new JobDispatch.Refused(StartRefusal.ALREADY_ASSIGNED));
        assertThat(sending.isDone()).isFalse();
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5))).isInstanceOf(JobDispatch.Dispatched.class);
    }

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();
    assertThat(responses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    second.reportStopped(job.getJobAttemptId());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(2 * jobSlots - 1);
    assertThat(sessions.runningExecutionTarget(reg(fromProto(job.getStreamSessionId())), "720p"))
        .contains(target);
  }

  @Test
  @DisplayName(
      "Should refuse a repeated dispatch without waiting for another worker when its job attempt"
          + " already runs")
  void shouldRefuseARepeatedDispatchWithoutWaitingForAnotherWorkerWhenItsJobAttemptAlreadyRuns()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    // Dispatch tries this hardware encoder's worker first.
    var preferred =
        ReportingWorker.connect(
            listener,
            registration(
                    WORKER_ID,
                    keyframeVerifiedHardwareEncoder(
                        VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"))
                .toBuilder()
                .setAvailableSlots(2)
                .build());
    var gate = new GatedDispatchObserver();
    var other =
        ReportingWorker.connect(listener, registration(UUID.randomUUID(), libx264Encoder()), gate);
    var job = encodeJob("h264");
    assertThat(sessions.dispatchTo(preferred.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);

    try (var sending =
        BoundedTask.start(() ->
            sessions.dispatchTo(
                other.executionTarget(), registered(encodeJob("h264")), Optional.empty()))) {
      try {
        assertThat(gate.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
        try (var repeated =
            BoundedTask.start(() -> sessions.dispatch(registered(job), Optional.empty()))) {
          assertThat(repeated.await(Duration.ofSeconds(2))).isEmpty();
        }

        assertThat(sending.isDone()).as("the other worker is still busy with a start").isFalse();
      } finally {
        gate.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5))).isInstanceOf(JobDispatch.Dispatched.class);
    }
  }

  @Test
  @DisplayName("Should ignore the first worker's reports when dispatch continued on another worker")
  void shouldIgnoreTheFirstWorkersReportsWhenDispatchContinuedOnAnotherWorker() {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var hardware =
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
    var observer = new GatedDispatchObserver();
    observer.reject = true;
    observer.dispatchRelease.countDown();
    var first = ReportingWorker.connect(listener, hardware, observer);
    var spare = UUID.randomUUID();
    var software = registration(spare, libx264Encoder());
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var second = ReportingWorker.connect(listener, software, collecting(responses));
    var job = encodeJob("h264");

    assertThat(sessions.dispatch(registered(job), Optional.empty()))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));

    assertThat(observer.dispatchReached.getCount()).as("the first worker was tried first").isZero();
    var running = responses.getLast().getStartVariant().getJob();
    assertThat(running.getJobAttemptId()).isNotEqualTo(job.getJobAttemptId());
    assertThat(running)
        .isEqualTo(
            softwareEncoderAskedFor(job).toBuilder()
                .setJobAttemptId(running.getJobAttemptId())
                .build());
    reportEverythingAbout(job, first);
    reportEverythingAbout(running, first);
    assertThat(events.getEventsOfType(JobAttemptProgressedEvent.class)).isEmpty();
    assertThat(events.getEventsOfType(JobAttemptCompletedEvent.class)).isEmpty();
    assertThat(sessions.isRunning(reg(fromProto(job.getStreamSessionId())), "720p")).isTrue();

    second.reportStarted(libx264Started(running.getJobAttemptId()));
    assertThat(second.upload(second.segmentOf(running, SegmentNames.mediaSegmentName(0))).isOk())
        .isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  private static void reportEverythingAbout(VariantJob job, ReportingWorker worker) {
    var id = job.getJobAttemptId();
    worker.reportStarted(nvencStarted(id));
    worker.reportProgress(JobAttemptProgress.newBuilder().setJobAttemptId(id).build());
    assertThat(worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0))).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    worker.reportCompleted(JobAttemptCompleted.newBuilder().setJobAttemptId(id).build());
    worker.reportFailed(JobAttemptFailed.newBuilder().setJobAttemptId(id).build());
  }

  @Test
  @DisplayName("Should admit the upload and confirm the encoder when both arrive during the send")
  void shouldAdmitTheUploadAndConfirmTheEncoderWhenBothArriveDuringTheSend() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new GatedDispatchObserver();
    var worker =
        ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()), observer);
    var job = encodeJob("h264");
    var started = libx264Started(job.getJobAttemptId());
    ReportingWorker.SegmentUpload upload;

    try (var sending =
        BoundedTask.start(() -> sessions.dispatch(registered(job), Optional.empty()))) {
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
      var report = new FutureTask<Void>(() -> worker.reportStarted(started), null);
      var admission =
          new FutureTask<>(
              () -> worker.startUpload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0))));
      try {
        LiveWorkerConnectionRegistryFixture.startBlocked(report);
        LiveWorkerConnectionRegistryFixture.startBlocked(admission);
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5))).isPresent();
      report.get(5, TimeUnit.SECONDS);
      upload = admission.get(5, TimeUnit.SECONDS);
      assertThat(upload.isEnded()).isFalse();
    }

    upload.sendData();
    assertThat(upload.complete().isOk()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should send a waiting stop only when the matching start succeeds")
  void shouldSendAWaitingStopOnlyWhenTheMatchingStartSucceeds(boolean reject) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new GatedDispatchObserver();
    observer.reject = reject;
    var target = ReportingWorker.connect(listener, registration(), observer).executionTarget();
    var job = variantJob();
    var stream = fromProto(job.getStreamSessionId());
    var id = fromProto(job.getJobAttemptId());
    var stop = new FutureTask<>(() -> sessions.stopVariant(reg(stream), "720p", id));

    try (var sending =
        BoundedTask.start(() -> sessions.dispatchTo(target, registered(job), Optional.empty()))) {
      try {
        assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
        LiveWorkerConnectionRegistryFixture.startBlocked(stop);
      } finally {
        observer.dispatchRelease.countDown();
      }

      var dispatched = sending.await(Duration.ofSeconds(5));
      if (reject) {
        assertThat(dispatched).isEqualTo(new JobDispatch.Refused(StartRefusal.SEND_FAILED));
      } else {
        assertThat(dispatched).isInstanceOf(JobDispatch.Dispatched.class);
      }

      assertThat(stop.get(5, TimeUnit.SECONDS)).isEqualTo(!reject);
    }

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    assertThat(observer.commands)
        .containsExactlyElementsOf(
            reject
                ? List.of(CommandCase.SESSION_ACCEPTED, CommandCase.START_VARIANT)
                : List.of(
                    CommandCase.SESSION_ACCEPTED,
                    CommandCase.START_VARIANT,
                    CommandCase.STOP_VARIANT));
  }

  @Test
  @DisplayName("Should reject a stale stop without waiting when another attempt is publishing")
  void shouldRejectAStaleStopWithoutWaitingWhenAnotherAttemptIsPublishing() throws Exception {
    var variant = HeldVariant.dispatch();
    var sessions = variant.sessions();
    var stream = variant.sessionId();
    var stale = UUID.randomUUID();
    var upload =
        variant.uploadToItsBytes(
            SegmentNames.mediaSegmentName(0),
            () -> {
              var stop = new FutureTask<>(() -> sessions.stopVariant(reg(stream), "720p", stale));
              Thread.startVirtualThread(stop);
              assertThat(stop).succeedsWithin(Duration.ofSeconds(3)).isEqualTo(false);
              return SegmentPublication.PUBLISHED;
            });
    try (var wake = variant.nextWake()) {
      assertThat(upload.complete().isOk()).isTrue();

      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(variant.isRunning()).isTrue();
    }
  }

  @Test
  @DisplayName("Should withhold the worker when its acceptance is still being sent")
  void shouldWithholdTheWorkerWhenItsAcceptanceIsStillBeingSent() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new BlockingAcceptanceObserver();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var registration =
          executor.submit(() -> ReportingWorker.connect(listener, registration(), observer));
      try {
        assertThat(observer.acceptanceReached.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
        assertThat(eligibleForStreamCopy(sessions)).isEmpty();
      } finally {
        observer.acceptanceRelease.countDown();
      }
      registration.get(5, TimeUnit.SECONDS);
    }

    sessions.holdBack(eligibleForStreamCopy(sessions).iterator().next(), Map.of());
    assertThat(observer.sent)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.HOLD_BACK);
  }

  private static Set<ExecutionTargetId> eligibleForStreamCopy(WorkerSessions sessions) {
    return sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty());
  }

  @Test
  @DisplayName("Should remove the connection when its initial acknowledgement fails")
  void shouldRemoveConnectionWhenInitialAcknowledgementFails() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var workerRegistration = registration();
    var observer = new RejectingAcceptanceObserver();

    assertThatThrownBy(() -> ReportingWorker.connect(listener, workerRegistration, observer))
        .isInstanceOf(RuntimeException.class);

    assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
    assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isEmpty();
  }

  @Test
  @DisplayName("Should keep the previous connection in use when its replacement's acceptance fails")
  void shouldKeepThePreviousConnectionInUseWhenItsReplacementsAcceptanceFails() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var originalResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var original =
        ReportingWorker.connect(listener, registration(), collecting(originalResponses))
            .executionTarget();
    var job = variantJob();
    var observer = RejectingAcceptanceObserver.held();

    try (var replacing =
        BoundedTask.start(() -> ReportingWorker.connect(listener, registration(), observer))) {
      try {
        assertThat(observer.acceptanceReached.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(eligibleForStreamCopy(sessions)).containsExactly(original);
        assertThat(sessions.dispatchTo(original, registered(job), Optional.empty()))
            .isInstanceOf(JobDispatch.Dispatched.class);
      } finally {
        observer.acceptanceRelease.countDown();
      }

      assertThatThrownBy(() -> replacing.await(Duration.ofSeconds(5)))
          .isInstanceOf(StatusRuntimeException.class);
    }

    assertThat(sessions.isRunning(reg(fromProto(job.getStreamSessionId())), "720p")).isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    assertThat(originalResponses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
  }

  @Test
  @DisplayName("Should keep both attempts of one variant when a replacement registration fails")
  void shouldKeepBothAttemptsOfOneVariantWhenAReplacementRegistrationFails() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var worker =
        ReportingWorker.connect(listener, registration(WORKER_ID, 2), collecting(responses));
    var first = variantJob();
    var second = first.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var stream = fromProto(first.getStreamSessionId());
    var firstId = fromProto(first.getJobAttemptId());
    assertThat(sessions.dispatch(registered(first), Optional.empty())).isPresent();
    assertThat(sessions.dispatch(registered(second), Optional.empty())).isPresent();

    var replacement = registration();
    var observer = new RejectingAcceptanceObserver();
    assertThatThrownBy(() -> ReportingWorker.connect(listener, replacement, observer))
        .isInstanceOf(StatusRuntimeException.class);

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    assertThat(sessions.stopVariant(reg(stream), "720p", firstId)).isTrue();
    assertThat(responses.getLast().getStopVariant().getJobAttemptId())
        .isEqualTo(first.getJobAttemptId());
    worker.reportStopped(first.getJobAttemptId());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    var upload = worker.segmentOf(second, SegmentNames.mediaSegmentName(0));
    assertThat(admitsUpload(worker, upload)).isTrue();
    var otherWorker = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 0));
    assertThat(admitsUpload(otherWorker, upload)).isFalse();
    sessions.stopStreamSession(reg(stream));
    assertThat(admitsUpload(worker, upload)).isFalse();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(2);
  }

  // Whether the server admits the upload's metadata, as it checks before it reads the bytes.
  private static boolean admitsUpload(
      ReportingWorker worker, SegmentUploadMetadata.Builder metadata) {
    var upload = worker.startUpload(metadata);
    if (upload.isEnded()) {
      return false;
    }

    upload.cancel();
    return true;
  }

  @Test
  @DisplayName(
      "Should accept a replacement worker before dispatching work to it when managing a connection")
  void shouldAcceptReplacementWorkerBeforeDispatchingWorkToItWhenManagingConnection()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var replacementClosing = new CountDownLatch(1);
    var continueReplacement = new CountDownLatch(1);
    var original = new BlockingCloseObserver(replacementClosing, continueReplacement);
    ReportingWorker.connect(listener, registration(), original);
    var replacementResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var replacement =
          executor.submit(() ->
              ReportingWorker.connect(listener, registration(), collecting(replacementResponses)));
      assertThat(replacementClosing.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(replacement).isNotDone();

      assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isPresent();
      continueReplacement.countDown();
      replacement.get(5, TimeUnit.SECONDS);
    } finally {
      continueReplacement.countDown();
    }

    assertThat(replacementResponses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
  }

  @Test
  @DisplayName("Should release only the old attempt when a replacement overtakes a named send")
  void shouldReleaseOnlyTheOldAttemptWhenAReplacementOvertakesANamedSend() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var held = sessions.heldSegmentRequests();
    var observer = new GatedDispatchObserver();
    var probing = registrationListingProbeVersion(WORKER_ID, 1).toBuilder();
    var old =
        ReportingWorker.connect(listener, probing.setBackgroundProbeCapacity(1).build(), observer)
            .executionTarget();
    var job = variantJob();
    var successor = variantJob();
    var replacement = new BlockingAcceptanceObserver();
    replacement.acceptanceRelease.countDown();
    // The replacement drains the old session's probe only after it has replaced the old session.
    var oldProbe =
        dispatched(
            sessions.dispatchProbe(
                ProbeRequest.newBuilder()
                    .setProbeAttemptId(toProto(UUID.randomUUID()))
                    .setSource(job.getSource())
                    .setProbeVersion(1)
                    .build()));

    try (var executor = Executors.newVirtualThreadPerTaskExecutor();
        var wake = held.nextWake(reg(fromProto(job.getStreamSessionId())), "720p")) {
      var pending =
          executor.submit(() -> sessions.dispatchTo(old, registered(job), Optional.empty()));
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
      var reconnect =
          executor.submit(() -> ReportingWorker.connect(listener, registration(), replacement));
      try {
        assertThat(oldProbe)
            .failsWithin(Duration.ofSeconds(5))
            .withThrowableOfType(ExecutionException.class)
            .withCauseInstanceOf(ProbeExecutionException.class);
        var listed =
            sessions.eligibleWorkers(
                SOURCE_NAMESPACE_ID, TranscodeDecision.getDefaultInstance(), Optional.empty());
        assertThat(listed).hasSize(1).doesNotContain(old);
        var target = listed.iterator().next();
        assertThat(sessions.dispatchTo(target, registered(successor), Optional.empty()))
            .isInstanceOf(JobDispatch.Dispatched.class);
        assertThat(replacement.sent.getLast().getStartVariant().getJob()).isEqualTo(successor);
        assertThat(pending).isNotDone();
        assertThat(wake.await(Duration.ZERO)).isFalse();
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(pending.get(5, TimeUnit.SECONDS))
          .isEqualTo(new JobDispatch.Refused(StartRefusal.SEND_FAILED));
      reconnect.get(5, TimeUnit.SECONDS);
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(sessions.isRunning(reg(fromProto(successor.getStreamSessionId())), "720p"))
          .isTrue();
      assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    }
  }

  @Test
  @DisplayName("Should report dispatch failure when a disconnect completes mid-dispatch")
  void shouldReportDispatchFailureWhenDisconnectCompletesMidDispatch() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new GatedDispatchObserver();
    var worker = ReportingWorker.connect(listener, registration(), observer);
    var job = variantJob();
    var streamSessionId = fromProto(job.getStreamSessionId());

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatching = executor.submit(() -> sessions.dispatch(registered(job), Optional.empty()));
      // The dispatcher is inside tryDispatch, mid-send, before its active-attempt put.
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();

      worker.disconnect();
      observer.dispatchRelease.countDown();

      assertThat(dispatching.get(5, TimeUnit.SECONDS)).isEmpty();
      assertThat(sessions.isRunning(reg(streamSessionId), job.getVariant().getVariantLabel()))
          .isFalse();
    }
  }

  @Test
  @DisplayName("Should roll back the old encode when a worker reconnects during send")
  void shouldRollBackTheOldEncodeWhenAWorkerReconnectsDuringSend() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var held = sessions.heldSegmentRequests();
    var observer = new GatedDispatchObserver();
    var registration = registration(WORKER_ID, libx264Encoder());
    var oldWorker = ReportingWorker.connect(listener, registration, observer);
    var job = encodeJob("h264");
    var stream = fromProto(job.getStreamSessionId());
    var variant = job.getVariant().getVariantLabel();
    var bound = Duration.ofSeconds(5);

    try (var wake = held.nextWake(reg(stream), variant);
        var sending =
            BoundedTask.start(() -> sessions.dispatch(registered(job), Optional.empty()))) {
      try {
        assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
        BoundedTask.runWithin(bound, oldWorker::disconnect);
        ReportingWorker.connect(listener, registration);
        assertThat(wake.await(Duration.ZERO)).isFalse();
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(bound)).isEmpty();
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(sessions.isRunning(reg(stream), variant)).isFalse();
      assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    }

    var replacement = job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(sessions.dispatch(registered(replacement), Optional.empty())).isPresent();
    try (var wake = held.nextWake(reg(stream), variant)) {
      oldWorker.reportStopped(job.getJobAttemptId());
      assertThat(wake.await(Duration.ZERO)).isFalse();
      assertThat(sessions.isRunning(reg(stream), variant)).isTrue();
      assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    }
  }

  @Test
  @DisplayName(
      "Should report dispatch failure when the worker call is cancelled but not yet reaped")
  void shouldReportDispatchFailureWhenWorkerCallIsCancelledButNotYetReaped() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new CancellableObserver();
    ReportingWorker.connect(listener, registration(), observer);
    observer.cancel();
    var job = variantJob();

    var dispatched = sessions.dispatch(registered(job), Optional.empty());

    assertThat(dispatched).isEmpty();
    assertThat(
            sessions.isRunning(
                reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel()))
        .isFalse();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should report health and capacity only for the requested source namespace when managing a connection")
  void shouldReportHealthAndCapacityOnlyForRequestedSourceNamespaceWhenManagingConnection() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration());
    var unavailableNamespace = UUID.randomUUID();

    assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
    assertThat(
            sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(sessions.hasConnectedWorker(unavailableNamespace)).isFalse();
    assertThat(sessions.availableSlots(unavailableNamespace)).isZero();
    assertThat(
            sessions.eligibleWorkers(unavailableNamespace, streamCopyDecision(), Optional.empty()))
        .isEmpty();
    assertThat(sessions.videoCopySupportByWorker(SOURCE_NAMESPACE_ID)).hasSize(1);
    assertThat(sessions.videoCopySupportByWorker(unavailableNamespace)).isEmpty();
  }

  @Test
  @DisplayName("Should total available capacity across distinct workers when managing a connection")
  void shouldTotalAvailableCapacityAcrossDistinctWorkersWhenManagingConnection() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var secondWorkerId = UUID.randomUUID();
    ReportingWorker.connect(listener, registration(WORKER_ID, 1));
    ReportingWorker.connect(listener, registration(secondWorkerId, 2));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(3);
    assertThat(
            sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .hasSize(2);

    assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isPresent();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(2);
  }

  @ParameterizedTest(name = "{2} encode")
  @CsvSource({"VIDEO_CODEC_FAMILY_AV1, libsvtav1, av1", "VIDEO_CODEC_FAMILY_HEVC, libx265, hevc"})
  @DisplayName(
      "Should dispatch an encode to a worker only when it advertises an encoder for"
          + " the codec family")
  void shouldDispatchAnEncodeToAWorkerOnlyWhenItAdvertisesAnEncoderForTheCodecFamily(
      VideoCodecFamily family, String encoder, String codecFamilyName) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var h264OnlyResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var familyResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var familyWorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        collecting(h264OnlyResponses));
    var job = encodeJob(codecFamilyName);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registration(familyWorkerId, softwareEncoder(family, encoder)),
        collecting(familyResponses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(h264OnlyResponses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED);
    assertThat(familyResponses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob())
        .isEqualTo(softwareEncoderAskedFor(job));
  }

  @Test
  @DisplayName("Should dispatch a stream copy to a worker when it advertises no encoder")
  void shouldDispatchAStreamCopyToAWorkerWhenItAdvertisesNoEncoder() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration());
    var copyJob =
        variantJob().toBuilder()
            .setDecision(
                TranscodeDecision.newBuilder()
                    .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
                    .setVideo(
                        VideoDecision.newBuilder()
                            .setMode(VideoMode.VIDEO_MODE_COPY)
                            .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1)))
            .build();

    assertThat(sessions.dispatch(registered(copyJob), Optional.empty())).isPresent();
  }

  @ParameterizedTest
  @EnumSource(
      value = AudioChannelLayout.class,
      names = {
        "AUDIO_CHANNEL_LAYOUT_TWO_POINT_ONE",
        "AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO",
        "AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO_BACK",
        "AUDIO_CHANNEL_LAYOUT_FOUR_POINT_ZERO",
        "AUDIO_CHANNEL_LAYOUT_QUAD",
        "AUDIO_CHANNEL_LAYOUT_QUAD_SIDE",
        "AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE",
        "AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE_BACK",
        "AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE",
        "AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE_WIDE"
      })
  @DisplayName(
      "Should require a worker that lists probe version 7 when a job names a layout"
          + " of 3, 4, 7 or 8 channels")
  void shouldRequireAWorkerThatListsProbeVersion7WhenAJobNamesALayoutOf3478Channels(
      AudioChannelLayout layout) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var version6Responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var version7Responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var version7WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener, registrationListingProbeVersion(WORKER_ID, 6), collecting(version6Responses));
    var job = audioEncodeJob(layout);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registrationListingProbeVersion(version7WorkerId, 7),
        collecting(version7Responses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(version6Responses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(version7Responses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob())
        .isEqualTo(job);
  }

  @Test
  @DisplayName(
      "Should dispatch and count a job that names a quad layout on a worker when it"
          + " lists only a later probe version")
  void shouldDispatchAndCountAJobThatNamesAQuadLayoutOnAWorkerWhenItListsOnlyALaterProbeVersion() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registrationListingProbeVersion(WORKER_ID, 8));
    var job = audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD);

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
  }

  @ParameterizedTest
  @EnumSource(
      value = AudioChannelLayout.class,
      names = {
        "AUDIO_CHANNEL_LAYOUT_UNSPECIFIED",
        "AUDIO_CHANNEL_LAYOUT_MONO",
        "AUDIO_CHANNEL_LAYOUT_STEREO",
        "AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO",
        "AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO_SIDE",
        "AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE",
        "AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE"
      })
  @DisplayName(
      "Should dispatch a job to a worker without probe version 7 when the job names"
          + " no layout or one of 1, 2, 5 or 6 channels")
  void shouldDispatchAJobToAWorkerWithoutProbeVersion7WhenTheJobNamesNoLayoutOrOneOf1256Channels(
      AudioChannelLayout layout) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registrationListingProbeVersion(WORKER_ID, 6));

    assertThat(sessions.dispatch(registered(audioEncodeJob(layout)), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should count free slots and offer execution targets only on probe version 7 workers when a"
          + " job names a quad layout")
  void shouldCountFreeSlotsAndOfferTargetsOnlyOnProbeVersion7WorkersWhenAJobNamesAQuadLayout() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var version7WorkerId = UUID.randomUUID();
    ReportingWorker.connect(listener, registrationListingProbeVersion(WORKER_ID, 6));
    var quad = audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD).getDecision();
    var stereo = audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO).getDecision();

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, quad, Optional.empty())).isZero();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, quad, Optional.empty())).isEmpty();

    ReportingWorker.connect(listener, registrationListingProbeVersion(version7WorkerId, 7));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, quad, Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, stereo, Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, quad, Optional.empty()))
        .singleElement()
        .isIn(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, stereo, Optional.empty()));
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, stereo, Optional.empty())).hasSize(2);
  }

  // A worker that knows no audio renditions reads a job with renditions as a job without an audio
  // mode and refuses it (#1025).
  @Test
  @DisplayName(
      "Should dispatch, count and offer a job with audio renditions on the worker that lists them"
          + " when a worker without them is also connected")
  void shouldDispatchCountAndOfferARenditionsJobOnTheListingWorkerWhenAnOlderWorkerIsConnected() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    var otherResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(
        listener, registrationListingProbeVersion(WORKER_ID, 7), collecting(otherResponses));
    var job = renditionsJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isZero();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEmpty();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registrationListingAudioRenditions(listingWorkerId, 7),
        collecting(listingResponses));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(otherResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(listingResponses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob())
        .isEqualTo(job);
  }

  // The layout rule of the multiplexed audio covers every rendition of a job (ADR 0105).
  @Test
  @DisplayName(
      "Should dispatch a job with audio renditions only to a worker that lists probe version 7"
          + " when a rendition other than the default track's names a 7.1 layout")
  void
      shouldDispatchAJobWithAudioRenditionsOnlyToAProbeVersion7WorkerWhenARenditionNamesA71Layout() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var version7WorkerId = UUID.randomUUID();
    var version7Responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(listener, registrationListingAudioRenditions(WORKER_ID, 6));
    var job = renditionsJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registrationListingAudioRenditions(version7WorkerId, 7),
        collecting(version7Responses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(version7Responses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  // A session delivers audio renditions when a connected worker of its source, busy or not, lists
  // them (ADR 0043).
  @Test
  @DisplayName(
      "Should report that a worker delivers audio renditions for its own source namespace alone"
          + " when a connected worker that lists them has no free slot")
  void shouldReportRenditionsDeliveredForItsOwnSourceAloneWhenAListingWorkerHasNoFreeSlot() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    ReportingWorker.connect(listener, registrationListingProbeVersion(WORKER_ID, 7));

    assertThat(sessions.deliversAudioRenditions(SOURCE_NAMESPACE_ID)).isFalse();

    ReportingWorker.connect(
        listener,
        registrationListingAudioRenditions(listingWorkerId, 7).toBuilder()
            .setAvailableSlots(0)
            .build());

    assertThat(sessions.deliversAudioRenditions(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(sessions.deliversAudioRenditions(UUID.randomUUID())).isFalse();
  }

  // A worker that predates a rewrite ignores the field and would deliver the copy unchanged, so
  // the server sends the job only to a worker that lists the rewrite (ADR 0036).
  @ParameterizedTest
  @EnumSource(
      value = BitstreamRewrite.class,
      names = {"BITSTREAM_REWRITE_UNSPECIFIED", "UNRECOGNIZED"},
      mode = EnumSource.Mode.EXCLUDE)
  @DisplayName(
      "Should dispatch a copy that lists a rewrite to a worker only when it lists the" + " rewrite")
  void shouldDispatchACopyThatListsARewriteToAWorkerOnlyWhenItListsTheRewrite(
      BitstreamRewrite rewrite) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var otherRewritesResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listingWorkerId = UUID.randomUUID();
    var otherRewrites =
        plannedOutputSupport()
            .addAllBitstreamRewrites(
                EnumSet.complementOf(
                    EnumSet.of(
                        rewrite,
                        BitstreamRewrite.BITSTREAM_REWRITE_UNSPECIFIED,
                        BitstreamRewrite.UNRECOGNIZED)));
    ReportingWorker.connect(
        listener,
        registrationSupporting(WORKER_ID, otherRewrites),
        collecting(otherRewritesResponses));
    var job = copyJob(pqCopy().addBitstreamRewrites(rewrite));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registrationSupporting(
            listingWorkerId, plannedOutputSupport().addBitstreamRewrites(rewrite)),
        collecting(listingResponses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(otherRewritesResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(listingResponses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob())
        .isEqualTo(job);
  }

  // A worker that predates the planned output refuses a copy that sets output_dynamic_range, and
  // it ignores the Dolby Vision output and the static HDR metadata (ADR 0013).
  @ParameterizedTest(name = "{0}")
  @MethodSource("plannedOutputCopies")
  @DisplayName(
      "Should dispatch a copy that carries a planned output to a worker only when it"
          + " lists the planned output")
  void shouldDispatchACopyThatCarriesAPlannedOutputToAWorkerOnlyWhenItListsThePlannedOutput(
      String plannedOutput, VideoDecision.Builder video) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var everyRewrite =
        WorkerCapabilities.newBuilder()
            .addAllBitstreamRewrites(
                EnumSet.complementOf(
                    EnumSet.of(
                        BitstreamRewrite.BITSTREAM_REWRITE_UNSPECIFIED,
                        BitstreamRewrite.UNRECOGNIZED)));
    ReportingWorker.connect(listener, registrationSupporting(WORKER_ID, everyRewrite));
    var job = copyJob(video);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registrationSupporting(listingWorkerId, plannedOutputSupport()),
        collecting(listingResponses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(listingResponses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  static Stream<Arguments> plannedOutputCopies() {
    return Stream.of(
        Arguments.of("a PQ range", pqCopy()),
        Arguments.of(
            "a Dolby Vision output alone",
            copyVideo()
                .setDolbyVisionOutput(
                    dolbyVisionOutput(DolbyVisionSampleEntry.DOLBY_VISION_SAMPLE_ENTRY_HVC1))),
        Arguments.of(
            "a mastering display alone",
            copyVideo().setMasteringDisplay(MasteringDisplayColorVolume.getDefaultInstance())),
        Arguments.of(
            "a content light level alone",
            copyVideo().setContentLightLevel(ContentLightLevel.getDefaultInstance())));
  }

  @ParameterizedTest
  @CsvSource({
    "DOLBY_VISION_SAMPLE_ENTRY_DVH1, VIDEO_COPY_FEATURE_DVH1_SAMPLE_ENTRY,"
        + " VIDEO_COPY_FEATURE_DAV1_SAMPLE_ENTRY",
    "DOLBY_VISION_SAMPLE_ENTRY_DAV1, VIDEO_COPY_FEATURE_DAV1_SAMPLE_ENTRY,"
        + " VIDEO_COPY_FEATURE_DVH1_SAMPLE_ENTRY"
  })
  @DisplayName(
      "Should dispatch a Dolby Vision copy in a dvh1 or dav1 sample entry to a worker"
          + " only when it lists that sample entry")
  void shouldDispatchADolbyVisionCopyInADvh1OrDav1SampleEntryToAWorkerOnlyWhenItListsIt(
      DolbyVisionSampleEntry sampleEntry, VideoCopyFeature needed, VideoCopyFeature other) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(
        listener,
        registrationSupporting(WORKER_ID, plannedOutputSupport().addVideoCopyFeatures(other)));
    var job = copyJob(pqCopy().setDolbyVisionOutput(dolbyVisionOutput(sampleEntry)));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registrationSupporting(
            listingWorkerId, plannedOutputSupport().addVideoCopyFeatures(needed)),
        collecting(listingResponses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(listingResponses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @ParameterizedTest
  @EnumSource(
      value = DolbyVisionSampleEntry.class,
      names = {"DOLBY_VISION_SAMPLE_ENTRY_HVC1", "DOLBY_VISION_SAMPLE_ENTRY_AV01"})
  @DisplayName(
      "Should dispatch a Dolby Vision copy in an hvc1 or av01 sample entry to a"
          + " worker when it lists only the planned output")
  void
      shouldDispatchADolbyVisionCopyInAnHvc1OrAv01SampleEntryToAWorkerWhenItListsOnlyThePlannedOutput(
          DolbyVisionSampleEntry sampleEntry) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registrationSupporting(WORKER_ID, plannedOutputSupport()));

    assertThat(
            sessions.dispatch(
                registered(copyJob(pqCopy().setDolbyVisionOutput(dolbyVisionOutput(sampleEntry)))),
                Optional.empty()))
        .isPresent();
  }

  // ADR 0036: the decision plans a profile 5 or 10.0 copy only when a connected worker writes its
  // dvh1 or dav1 sample entry, so the registry reports the Dolby Vision sample entries that each
  // worker lists.
  @ParameterizedTest(name = "{0}")
  @MethodSource("dolbyVisionSampleEntryFeatures")
  @DisplayName(
      "Should report the Dolby Vision sample entries that a worker lists when the worker registers")
  void shouldReportTheDolbyVisionSampleEntriesThatAWorkerListsWhenTheWorkerRegisters(
      String features, List<Integer> featureValues, Set<VideoSampleEntry> sampleEntries) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener,
        registrationSupporting(
            WORKER_ID, plannedOutputSupport().addAllVideoCopyFeaturesValue(featureValues)));

    assertThat(sessions.videoCopySupportByWorker(SOURCE_NAMESPACE_ID))
        .singleElement()
        .extracting(WorkerVideoCopySupport::dolbyVisionSampleEntries)
        .isEqualTo(sampleEntries);
  }

  static Stream<Arguments> dolbyVisionSampleEntryFeatures() {
    var dvh1 = VideoCopyFeature.VIDEO_COPY_FEATURE_DVH1_SAMPLE_ENTRY_VALUE;
    var dav1 = VideoCopyFeature.VIDEO_COPY_FEATURE_DAV1_SAMPLE_ENTRY_VALUE;
    return Stream.of(
        Arguments.of("the planned output alone", List.of(), Set.of()),
        Arguments.of("dvh1", List.of(dvh1), Set.of(VideoSampleEntry.DVH1)),
        Arguments.of("dav1", List.of(dav1), Set.of(VideoSampleEntry.DAV1)),
        Arguments.of(
            "dvh1 and dav1",
            List.of(dvh1, dav1),
            Set.of(VideoSampleEntry.DVH1, VideoSampleEntry.DAV1)),
        Arguments.of("a feature this server does not know", List.of(99), Set.of()));
  }

  // An encode always carries its planned range, and the planned output feature covers only copies.
  @Test
  @DisplayName(
      "Should dispatch an encode with its planned range to a worker when it lists no"
          + " copy feature")
  void shouldDispatchAnEncodeWithItsPlannedRangeToAWorkerWhenItListsNoCopyFeature() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
    var encode = encodeJob("h264").toBuilder();
    encode.getDecisionBuilder().getVideoBuilder().setOutputDynamicRange(sdrRange());

    assertThat(sessions.dispatch(registered(encode.build()), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should count free slots and offer execution targets only on workers that list"
          + " the rewrite when a copy lists one")
  void shouldCountFreeSlotsAndOfferTargetsOnlyOnWorkersThatListTheRewriteWhenACopyListsOne() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    ReportingWorker.connect(listener, registrationSupporting(WORKER_ID, plannedOutputSupport()));
    var stripping =
        copyJob(
                pqCopy()
                    .addBitstreamRewrites(BitstreamRewrite.BITSTREAM_REWRITE_STRIP_DOLBY_VISION))
            .getDecision();

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, stripping, Optional.empty())).isZero();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .isEmpty();

    var listingSessionId =
        ReportingWorker.connect(
            listener,
            registrationSupporting(
                listingWorkerId,
                plannedOutputSupport()
                    .addBitstreamRewrites(BitstreamRewrite.BITSTREAM_REWRITE_STRIP_DOLBY_VISION)));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .containsExactly(listingSessionId.executionTarget());
  }

  // An older worker refuses an encode beyond 8-bit SDR, and an encoder passing the 8-bit test can
  // fail a 10-bit one (streamarr/streamarr-transcode-worker#27), so such encodes go only to a
  // worker whose encoder lists every needed feature (#397).
  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesBeyond8BitSdr")
  @DisplayName(
      "Should dispatch a 10-bit or HDR encode only to the worker listing every needed feature when"
          + " another worker's encoder of the codec family lacks one")
  void shouldDispatchA10BitOrHdrEncodeOnlyToTheWorkerListingEveryNeededFeatureWhenAnotherLacksOne(
      String encode, VideoDecision.Builder video, List<VideoEncodeFeature> needed) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var everyOtherFeature = EnumSet.complementOf(EnumSet.copyOf(needed));
    everyOtherFeature.removeAll(
        EnumSet.of(
            VideoEncodeFeature.VIDEO_ENCODE_FEATURE_UNSPECIFIED, VideoEncodeFeature.UNRECOGNIZED));
    var partialFeatures = new ArrayList<>(everyOtherFeature);
    partialFeatures.addAll(needed.subList(1, needed.size()));
    ReportingWorker.connect(
        listener, registration(WORKER_ID, svtAv1Encoder(partialFeatures), libx264Encoder()));
    var job = encodeJob(video);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    ReportingWorker.connect(
        listener,
        registration(listingWorkerId, svtAv1Encoder(needed)),
        collecting(listingResponses));

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(listingResponses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .extracting(response -> response.getStartVariant().getJob())
        .containsExactly(softwareEncoderAskedFor(job));
  }

  static Stream<Arguments> encodesBeyond8BitSdr() {
    var standard =
        Av1EncodeCase.encodes()
            .filter(encode -> !encode.features().isEmpty())
            .map(encode ->
                Arguments.of(encode.source().toString(), videoFor(encode), encode.features()));
    var unknown = sdrRange().toBuilder().setCompatibleBaseValue(99).build();
    var other =
        Stream.of(
            Arguments.of(
                "9-bit SDR",
                av1Encode(sdrRange()).setOutputBitDepth(9),
                List.of(VIDEO_ENCODE_FEATURE_TEN_BIT)),
            Arguments.of(
                "12-bit SDR",
                av1Encode(sdrRange()).setOutputBitDepth(12),
                List.of(VIDEO_ENCODE_FEATURE_TEN_BIT)),
            Arguments.of(
                "an unknown output range above 8 bits",
                av1Encode(unknown).setOutputBitDepth(10),
                List.of(VIDEO_ENCODE_FEATURE_TEN_BIT)),
            Arguments.of(
                "an unspecified output range above 8 bits",
                av1Encode(VideoDynamicRange.getDefaultInstance()).setOutputBitDepth(10),
                List.of(VIDEO_ENCODE_FEATURE_TEN_BIT)),
            Arguments.of(
                "no compatible base above 8 bits",
                av1Encode(rangeOf(CompatibleBase.COMPATIBLE_BASE_NONE)).setOutputBitDepth(10),
                List.of(VIDEO_ENCODE_FEATURE_TEN_BIT)),
            Arguments.of(
                "PQ from an unknown source range",
                av1Encode(rangeOf(COMPATIBLE_BASE_PQ))
                    .setOutputBitDepth(10)
                    .setSourceDynamicRange(unknown),
                List.of(VIDEO_ENCODE_FEATURE_PQ)),
            Arguments.of(
                "PQ without a depth",
                av1Encode(rangeOf(COMPATIBLE_BASE_PQ)),
                List.of(VIDEO_ENCODE_FEATURE_PQ)),
            Arguments.of(
                "HLG without a depth",
                av1Encode(rangeOf(COMPATIBLE_BASE_HLG)),
                List.of(VIDEO_ENCODE_FEATURE_HLG)));
    return Stream.concat(standard, other);
  }

  private static VideoDecision.Builder videoFor(Av1EncodeCase encode) {
    var video =
        av1Encode(rangeOf(encode.output().wireBase)).setOutputBitDepth(encode.output().bitDepth);
    if (encode.source() == Picture.DOLBY_VISION_PROFILE_5) {
      video.setSourceDynamicRange(
          rangeOf(CompatibleBase.COMPATIBLE_BASE_NONE).toBuilder()
              .setDolbyVisionPresent(DolbyVisionPresent.getDefaultInstance()));
    }

    return video;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("eightBitSdrEncodes")
  @DisplayName(
      "Should dispatch an 8-bit SDR encode when the worker's encoder lists no encode feature, also"
          + " when an older server names no bit depth")
  void shouldDispatchAn8BitSdrEncodeWhenTheWorkersEncoderListsNoEncodeFeature(
      String encode, VideoDecision.Builder video) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(
        listener, registration(WORKER_ID, svtAv1Encoder(List.of())), collecting(responses));
    var job = encodeJob(video);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(responses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .extracting(response -> response.getStartVariant().getJob())
        .containsExactly(softwareEncoderAskedFor(job));
  }

  static Stream<Arguments> eightBitSdrEncodes() {
    return Stream.of(
        Arguments.of("an 8-bit SDR encode", av1Encode(sdrRange()).setOutputBitDepth(8)),
        Arguments.of("an SDR encode from an older server", av1Encode(sdrRange())),
        Arguments.of(
            "an unknown output range at 8 bits",
            av1Encode(sdrRange().toBuilder().setCompatibleBaseValue(99).build())
                .setOutputBitDepth(8)));
  }

  @Test
  @DisplayName(
      "Should count free slots and offer execution targets only on workers whose"
          + " encoder lists the feature when an encode is HDR")
  void
      shouldCountFreeSlotsAndOfferTargetsOnlyOnWorkersWhoseEncoderListsTheFeatureWhenAnEncodeIsHdr() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var listingWorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT))));
    var hdr10 =
        encodeJob(av1Encode(rangeOf(CompatibleBase.COMPATIBLE_BASE_PQ)).setOutputBitDepth(10))
            .getDecision();

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, hdr10, Optional.empty())).isZero();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, hdr10, Optional.empty())).isEmpty();

    var listingSessionId =
        ReportingWorker.connect(
            listener,
            registration(
                listingWorkerId,
                svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ))));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, hdr10, Optional.empty())).isOne();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, hdr10, Optional.empty()))
        .containsExactly(listingSessionId.executionTarget());
  }

  // The decision plans an encode only in a codec family whose encoder a worker with a free slot
  // runs, so a busy worker's encode features must not plan an encode that only it writes. The
  // refusal of an encode that no free worker runs still counts busy workers' encoders.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @Test
  @DisplayName(
      "Should list only the encoders of a worker with a free slot as encodable, and"
          + " every worker's as verified, when another worker is busy")
  void
      shouldListOnlyAFreeWorkersEncodersAsEncodableAndEveryWorkersAsVerifiedWhenAnotherWorkerIsBusy() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var idleWorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ))));
    assertThat(sessions.dispatch(registered(encodeJob(av1Encode(sdrRange()))), Optional.empty()))
        .isPresent();
    ReportingWorker.connect(
        listener,
        registration(
            idleWorkerId,
            svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT)).toBuilder()
                .addEncodeFeaturesValue(99)
                .build()));

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).advertised())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, VERIFIED).advertised())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactlyInAnyOrder(
            Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.PQ),
            Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
  }

  @Test
  @DisplayName("Should preserve earlier offers without reserving a slot when the last slot fills")
  void shouldPreserveEarlierOffersWithoutReservingASlotWhenTheLastSlotFills() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener,
        withSoftwareEncoder(registration(WORKER_ID, av1Nvenc()), svtAv1Encoder(List.of())));

    var before = sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);
    assertThat(sessions.dispatch(registered(encodeJob("av1")), Optional.empty())).isPresent();
    var busy = sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);

    assertThat(before.hardwareCodecFamilies()).containsExactly("av1");
    assertThat(before.software()).hasSize(1);
    assertThat(busy.advertised()).isEmpty();
    assertThat(busy.software()).isEmpty();
    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, VERIFIED)).isEqualTo(before);
  }

  // A software encode after a hardware encoder failure runs on the software encoder, so its plan
  // reads the software encoders apart from the hardware encoders of the same codec family
  // (ADR 0044).
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @Test
  @DisplayName(
      "Should list the software encoders apart from the hardware encoders, the"
          + " encodable ones only from workers with a free slot, when workers offer both")
  void shouldListTheSoftwareEncodersApartFromTheHardwareEncodersWhenWorkersOfferBoth() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var idleWorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        withSoftwareEncoder(
            registration(WORKER_ID, av1Nvenc()),
            svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ))));
    assertThat(sessions.dispatch(registered(encodeJob(av1Encode(sdrRange()))), Optional.empty()))
        .isPresent();
    ReportingWorker.connect(
        listener,
        withSoftwareEncoder(
            registration(idleWorkerId, av1Nvenc()),
            svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT))));

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).software())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
    var verified = sessions.encoders(SOURCE_NAMESPACE_ID, VERIFIED);
    assertThat(verified.software())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactlyInAnyOrder(
            Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.PQ),
            Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
    assertThat(verified.advertised())
        .extracting(encoder -> encoder.backend().encoder())
        .containsExactly("av1_nvenc", "av1_nvenc");
  }

  private static WorkerVerifiedVideoEncoder av1Nvenc() {
    return keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc");
  }

  private static WorkerRegistration withSoftwareEncoder(
      WorkerRegistration registration, WorkerVerifiedVideoEncoder softwareEncoder) {
    var withSoftware = registration.toBuilder();
    withSoftware.getCapabilitiesBuilder().addSoftwareVideoEncoders(softwareEncoder);
    return withSoftware.build();
  }

  // A later job attempt must run the pinned backend, which decides the variant's initialization
  // segment, but encode features that its output does not need must not keep it off a worker.
  @ParameterizedTest(name = "{0}")
  @MethodSource("encodes")
  @DisplayName(
      "Should restart a pinned variant on a worker when its same encoder lists encode features that"
          + " the pin did not list")
  void shouldRestartAPinnedVariantOnAWorkerWhenItsSameEncoderListsFeaturesThatThePinDidNotList(
      Av1EncodeCase encode) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var sessionId =
        ReportingWorker.connect(
            listener,
            registration(
                WORKER_ID,
                svtAv1Encoder(
                    List.of(
                        VIDEO_ENCODE_FEATURE_TEN_BIT,
                        VIDEO_ENCODE_FEATURE_HLG,
                        VIDEO_ENCODE_FEATURE_PQ,
                        VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ))));
    var pinned = WorkerVerifiedEncoderFixture.libsvtav1();
    var job = encodeJob(videoFor(encode));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isOne();
    assertThat(
            sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .containsExactly(sessionId.executionTarget());
    assertThat(sessions.dispatch(registered(job), Optional.of(pinned))).isPresent();
  }

  static Stream<Av1EncodeCase> encodes() {
    return Av1EncodeCase.encodes();
  }

  static Stream<Arguments> neededFeaturesMissingFromThePinnedEncoder() {
    return Av1EncodeCase.encodes()
        .flatMap(
            encode -> encode.features().stream().map(missing -> Arguments.of(encode, missing)));
  }

  // The pin listed every needed feature, so only the worker's current encoder can refuse the job.
  @ParameterizedTest(name = "{0}, missing {1}")
  @MethodSource("neededFeaturesMissingFromThePinnedEncoder")
  @DisplayName(
      "Should keep a pinned variant off a worker when its same encoder lacks a feature that the"
          + " output needs")
  void shouldKeepAPinnedVariantOffAWorkerWhenItsSameEncoderLacksAFeatureThatTheOutputNeeds(
      Av1EncodeCase encode, VideoEncodeFeature missing) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var remaining = encode.features().stream().filter(feature -> feature != missing).toList();
    ReportingWorker.connect(listener, registration(WORKER_ID, svtAv1Encoder(remaining)));
    var pinned =
        RemoteEncoderBackendMapper.workerVerifiedEncoder(svtAv1Encoder(encode.features()))
            .orElseThrow();
    var job = encodeJob(videoFor(encode));

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isZero();
    assertThat(
            sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isEmpty();
    assertThat(sessions.dispatch(registered(job), Optional.of(pinned))).isEmpty();
  }

  private static VideoDecision.Builder av1Encode(VideoDynamicRange outputRange) {
    return VideoDecision.newBuilder()
        .setMode(VideoMode.VIDEO_MODE_ENCODE)
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1)
        .setSourceDynamicRange(outputRange)
        .setOutputDynamicRange(outputRange);
  }

  private static VariantJob encodeJob(VideoDecision.Builder video) {
    var job = encodeJob("av1").toBuilder();
    job.getDecisionBuilder().setVideo(video);
    return job.build();
  }

  private static VideoDynamicRange rangeOf(CompatibleBase base) {
    return sdrRange().toBuilder().setCompatibleBase(base).build();
  }

  // A later job attempt of a pinned variant carries the session's audio, so the pinned queries
  // agree with dispatch about which workers encode its layout.
  @Test
  @DisplayName(
      "Should count a pinned encode's free slots and targets only on probe version 7 workers when"
          + " its job names a quad layout")
  void
      shouldCountAPinnedEncodesFreeSlotsAndTargetsOnlyOnProbeVersion7WorkersWhenItsJobNamesAQuadLayout() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var version7WorkerId = UUID.randomUUID();
    ReportingWorker.connect(listener, libx264RegistrationListingProbeVersion(WORKER_ID, 6));
    var version7WorkerSessionId =
        ReportingWorker.connect(
            listener, libx264RegistrationListingProbeVersion(version7WorkerId, 7));
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var quad = h264EncodeNaming(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD);
    var stereo = h264EncodeNaming(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, quad, Optional.of(pinned))).isOne();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, quad, Optional.of(pinned)))
        .containsExactly(version7WorkerSessionId.executionTarget());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, stereo, Optional.of(pinned)))
        .isEqualTo(2);
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, stereo, Optional.of(pinned)))
        .hasSize(2);
  }

  @Test
  @DisplayName(
      "Should count only software and keyframe-verified encoders when reporting the codec families that workers encode")
  void shouldCountOnlySoftwareAndKeyframeVerifiedEncodersWhenReportingEncodableCodecFamilies() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var otherWorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"),
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc")));
    var otherWorker = registration(otherWorkerId).toBuilder();
    otherWorker
        .getCapabilitiesBuilder()
        .addVideoEncoders(softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"))
        .addVideoEncoders(
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_UNSPECIFIED, "libvpx-vp9"))
        .addVideoEncoders(
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "hevc_nvenc").toBuilder()
                .setKeyframeVerified(true));
    var unreachableNamespace = UUID.randomUUID();

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies()).isEmpty();

    ReportingWorker.connect(listener, otherWorker.build());

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .containsExactlyInAnyOrder("hevc", "av1");
    assertThat(sessions.encoders(unreachableNamespace, FREE_NOW).codecFamilies()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should count an encode's free slots only on workers that encode its codec"
          + " family, and a copy's slots as unbounded on every worker, when the workers"
          + " encode different codec families")
  void
      shouldCountAnEncodesFreeSlotsOnlyOnWorkersThatEncodeItsCodecFamilyWhenTheWorkersEncodeDifferentFamilies() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var av1WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));
    ReportingWorker.connect(
        listener,
        registration(
            av1WorkerId, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")));
    var hevcCopy =
        encodeJob("hevc").getDecision().toBuilder()
            .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
            .setVideo(
                VideoDecision.newBuilder()
                    .setMode(VideoMode.VIDEO_MODE_COPY)
                    .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC))
            .build();

    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("av1").getDecision(), Optional.empty()))
        .isOne();
    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("hevc").getDecision(), Optional.empty()))
        .isZero();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, hevcCopy, Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
  }

  @Test
  @DisplayName(
      "Should dispatch two copies and an encode and refuse a second encode when the worker has one slot")
  void shouldDispatchTwoCopiesAndAnEncodeAndRefuseASecondEncodeWhenTheWorkerHasOneSlot() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));

    // The encode dispatches beside a copy, and the second copy while the encode holds the slot.
    assertThat(sessions.dispatch(registered(remuxJob()), Optional.empty())).isPresent();
    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.empty())).isPresent();
    assertThat(
            sessions.dispatch(
                registered(audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)),
                Optional.empty()))
        .isPresent();
    var secondEncode = registered(encodeJob("h264"));

    assertThatThrownBy(() -> sessions.dispatch(secondEncode, Optional.empty()))
        .isInstanceOf(NoFreeJobSlotException.class);
  }

  @Test
  @DisplayName(
      "Should leave a copy's slots unbounded and its execution targets in place when every slot holds an encode")
  void shouldLeaveACopysSlotsUnboundedAndItsTargetsInPlaceWhenEverySlotHoldsAnEncode() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));

    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.empty())).isPresent();

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.empty()))
        .isZero();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
    assertThat(sessions.availableSlots(UUID.randomUUID(), streamCopyDecision(), Optional.empty()))
        .isZero();
  }

  @Test
  @DisplayName(
      "Should offer an encode only the workers that encode its codec family as"
          + " execution targets when the workers encode different codec families")
  void
      shouldOfferAnEncodeOnlyTheWorkersThatEncodeItsCodecFamilyWhenTheWorkersEncodeDifferentFamilies() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var av1WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));
    ReportingWorker.connect(
        listener,
        registration(
            av1WorkerId, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")));
    var allWorkers =
        sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty());

    var av1Targets =
        sessions.eligibleWorkers(
            SOURCE_NAMESPACE_ID, encodeJob("av1").getDecision(), Optional.empty());

    assertThat(allWorkers).hasSize(2);
    assertThat(av1Targets).singleElement().isIn(allWorkers);
    assertThat(
            sessions.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.empty()))
        .singleElement()
        .isIn(allWorkers)
        .isNotEqualTo(av1Targets.iterator().next());
  }

  @Test
  @DisplayName("Should leave out a codec family when every worker that encodes it has no free slot")
  void shouldLeaveOutACodecFamilyWhenEveryWorkerThatEncodesItHasNoFreeSlot() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var av1WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));
    ReportingWorker.connect(
        listener,
        registration(
            av1WorkerId, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")));

    assertThat(sessions.dispatch(registered(encodeJob("av1")), Optional.empty())).isPresent();

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .containsOnly("h264");
  }

  @Test
  @DisplayName(
      "Should report a codec family as encoded in hardware only when a worker with a free slot"
          + " counts a hardware encoder for it")
  void
      shouldReportACodecFamilyAsEncodedInHardwareOnlyWhenAWorkerWithAFreeSlotCountsAHardwareEncoderForIt() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"),
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "hevc_nvenc"),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies())
        .containsExactly("av1");
    assertThat(sessions.encoders(UUID.randomUUID(), FREE_NOW).hardwareCodecFamilies()).isEmpty();

    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.empty())).isPresent();

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a codec family among the verified hardware families when the worker that counts"
          + " its hardware encoder has no free slot")
  void
      shouldKeepACodecFamilyAmongTheVerifiedHardwareFamiliesWhenTheWorkerThatCountsItsHardwareEncoderHasNoFreeSlot() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"),
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "hevc_nvenc"),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));

    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.empty())).isPresent();

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies()).isEmpty();
    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, VERIFIED).hardwareCodecFamilies())
        .containsExactly("av1");
    assertThat(sessions.encoders(UUID.randomUUID(), VERIFIED).hardwareCodecFamilies()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start AV1 variants on the hardware AV1 worker until it has no free slot when a"
          + " software AV1 worker registered first")
  void
      shouldStartAv1VariantsOnTheHardwareAv1WorkerUntilItHasNoFreeSlotWhenASoftwareAv1WorkerRegisteredFirst() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    registerSoftwareThenHardwareAv1Workers(listener);

    var first = sessions.dispatch(registered(encodeJob("av1")), Optional.empty()).orElseThrow();
    var second = sessions.dispatch(registered(encodeJob("av1")), Optional.empty()).orElseThrow();

    assertThat(first.dispatch())
        .isInstanceOfSatisfying(
            VariantDispatch.Encode.class,
            encode -> assertThat(encode.encoder().backend().encoder()).isEqualTo("av1_nvenc"));
    assertThat(second.dispatch())
        .isInstanceOfSatisfying(
            VariantDispatch.Encode.class,
            encode -> assertThat(encode.encoder().backend().encoder()).isEqualTo("libsvtav1"));
  }

  @Test
  @DisplayName(
      "Should list the hardware AV1 worker first among an AV1 variant's execution targets when a"
          + " software AV1 worker registered first")
  void
      shouldListTheHardwareAv1WorkerFirstAmongAnAv1VariantsExecutionTargetsWhenASoftwareAv1WorkerRegisteredFirst() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var hardwareTarget = registerSoftwareThenHardwareAv1Workers(listener);

    var targets =
        sessions.eligibleWorkers(
            SOURCE_NAMESPACE_ID, encodeJob("av1").getDecision(), Optional.empty());

    assertThat(targets).hasSize(2).first().isEqualTo(hardwareTarget);
  }

  @Test
  @DisplayName(
      "Should start a variant on the software worker when the hardware worker ordered next loses its"
          + " encoder while the dispatch waits on the first hardware worker")
  void
      shouldStartVariantOnSoftwareWorkerWhenHardwareWorkerOrderedNextLosesItsEncoderWhileDispatchWaitsOnFirstHardwareWorker()
          throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var nvenc =
        keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc");
    var gated = new GatedDispatchObserver();
    var gatedSession = ReportingWorker.connect(listener, registration(WORKER_ID, nvenc), gated);
    var withdrawnWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    var withdrawnRegistration = registration(withdrawnWorkerId, 2).toBuilder();
    withdrawnRegistration.getCapabilitiesBuilder().addVideoEncoders(nvenc);
    var withdrawnSession = ReportingWorker.connect(listener, withdrawnRegistration.build());
    var softwareWorkerId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
    ReportingWorker.connect(listener, registration(softwareWorkerId, libx264Encoder()));
    var running = encodeJob("h264");
    assertThat(
            sessions.dispatchTo(
                withdrawnSession.executionTarget(),
                registered(running),
                Optional.of(RemoteEncoderBackendMapper.workerVerifiedEncoder(nvenc).orElseThrow())))
        .isInstanceOf(JobDispatch.Dispatched.class);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatching =
          executor.submit(() -> sessions.dispatch(registered(encodeJob("h264")), Optional.empty()));
      assertThat(gated.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();

      withdrawnSession.reportStarted(libx264Started(running.getJobAttemptId()));
      gatedSession.disconnect();
      gated.dispatchRelease.countDown();

      assertThat(dispatching.get(5, TimeUnit.SECONDS))
          .map(JobDispatch.Dispatched::dispatch)
          .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
    } finally {
      gated.dispatchRelease.countDown();
    }
  }

  // The gated worker admitted the same encoder, so only the withdrawn feature refuses the next one.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should send no start to the worker ordered next when its encoder stops listing Dolby Vision"
          + " conversion while the dispatch waits on the first worker")
  void
      shouldSendNoStartToTheWorkerOrderedNextWhenItsEncoderStopsListingDolbyVisionConversionWhileTheDispatchWaitsOnTheFirstWorker(
          boolean pinned) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var dolbyVisionToPq = svtAv1Encoder(Av1EncodeCase.DOLBY_VISION_TO_PQ.features());
    var gated = new GatedDispatchObserver();
    var gatedSession =
        ReportingWorker.connect(listener, registration(WORKER_ID, dolbyVisionToPq), gated);
    var nextWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    var nextResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var nextSession =
        ReportingWorker.connect(
            listener, registration(nextWorkerId, dolbyVisionToPq), collecting(nextResponses));
    var pqOnly =
        VideoEncodersChanged.newBuilder()
            .addVideoEncoders(svtAv1Encoder(List.of(VIDEO_ENCODE_FEATURE_PQ)))
            .build();

    var job = encodeJob(videoFor(Av1EncodeCase.DOLBY_VISION_TO_PQ));
    var pin =
        pinned
            ? RemoteEncoderBackendMapper.workerVerifiedEncoder(dolbyVisionToPq)
            : Optional.<WorkerVerifiedEncoder>empty();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), pin))
        .contains(nextSession.executionTarget());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), pin)).isPositive();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatching = executor.submit(() -> sessions.dispatch(registered(job), pin));
      assertThat(gated.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();

      nextSession.reportVideoEncoders(pqOnly);
      gatedSession.disconnect();
      gated.dispatchRelease.countDown();

      assertThat(dispatching.get(5, TimeUnit.SECONDS)).isEmpty();
    } finally {
      gated.dispatchRelease.countDown();
    }

    assertThat(nextResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  private static ExecutionTargetId registerSoftwareThenHardwareAv1Workers(
      InProcessListener listener) {
    var hardwareWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")));
    var hardwareSession =
        ReportingWorker.connect(
            listener,
            registration(
                    hardwareWorkerId,
                    keyframeVerifiedHardwareEncoder(
                        VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"))
                .toBuilder()
                .setAvailableSlots(1)
                .build());
    return hardwareSession.executionTarget();
  }

  @ParameterizedTest(name = "{2} encode with only {1}")
  @CsvSource({
    "VIDEO_CODEC_FAMILY_AV1, av1_nvenc, av1",
    "VIDEO_CODEC_FAMILY_HEVC, hevc_nvenc, hevc",
    "VIDEO_CODEC_FAMILY_H264, h264_nvenc, h264"
  })
  @DisplayName(
      "Should refuse an encode when the worker's only encoder for the codec family is"
          + " unverified hardware")
  void shouldRefuseAnEncodeWhenTheWorkersOnlyEncoderForTheCodecFamilyIsUnverifiedHardware(
      VideoCodecFamily family, String encoder, String codecFamilyName) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, hardwareEncoder(family, encoder)));

    assertThat(sessions.dispatch(registered(encodeJob(codecFamilyName)), Optional.empty()))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should survive stopping a session whose worker call is cancelled but not yet reaped when managing a connection")
  void
      shouldSurviveStoppingSessionWhoseWorkerCallIsCancelledButNotYetReapedWhenManagingConnection() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var observer = new CancellableObserver();
    ReportingWorker.connect(listener, registration(), observer);
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    observer.cancel();
    var streamSessionId = fromProto(job.getStreamSessionId());

    sessions.stopStreamSession(reg(streamSessionId));

    assertThat(sessions.isRunning(reg(streamSessionId), job.getVariant().getVariantLabel()))
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should not block worker disconnect while a segment publish is in progress when managing a connection")
  void shouldNotBlockDisconnectWhileSegmentPublishInProgressWhenManagingConnection()
      throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var registration =
        WorkerRegistration.newBuilder()
            .setWorker(
                WorkerIdentity.newBuilder()
                    .setWorkerId(toProto(WORKER_ID))
                    .setBootId(toProto(UUID.randomUUID())))
            .setCapabilities(
                WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID)))
            .setAvailableSlots(1)
            .build();
    var worker =
        ReportingWorker.connect(listener, registration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    var inPublish = new CountDownLatch(1);
    var releasePublish = new CountDownLatch(1);
    store.publishNextAs(() -> {
      inPublish.countDown();
      try {
        if (!releasePublish.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Timed out waiting to release segment publication");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }

      return SegmentPublication.PUBLISHED;
    });
    store.publishNextAs(() -> {
      throw new AssertionError("Published a queued upload after disconnect");
    });
    var segment = worker.segmentOf(job, SegmentNames.mediaSegmentName(0));
    var publishingUpload = worker.startUpload(segment);
    publishingUpload.sendData();
    var queuedUpload = worker.startUpload(segment);
    queuedUpload.sendData();

    var bound = Duration.ofSeconds(2);
    try (var publishing = BoundedTask.start(publishingUpload::complete)) {
      assertThat(inPublish.await(5, TimeUnit.SECONDS)).isTrue();
      try (var queued = BoundedTask.start(queuedUpload::complete)) {
        await().atMost(bound).until(queued::isBlockedOnAMonitor);
        BoundedTask.runWithin(bound, worker::disconnect);
        releasePublish.countDown();

        assertThat(publishing.await(Duration.ofSeconds(5)).isOk()).isTrue();
        assertThat(queued.await(bound).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
      }
    } finally {
      releasePublish.countDown();
    }
  }

  @Test
  @DisplayName(
      "Should count a refused initialization segment when its worker disconnects during the publication")
  void shouldCountRefusedInitializationSegmentWhenItsWorkerDisconnectsDuringPublication() {
    var meterRegistry = new SimpleMeterRegistry();
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions().meterRegistry(meterRegistry).segmentStore(store));
    var sessions = listener.sessions();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var worker = ReportingWorker.connect(listener, registration(), collecting(responses));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    // The disconnect drains the attempt while the refused upload holds the connection monitor.
    store.publishNextAs(() -> {
      worker.disconnect();
      return SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS;
    });
    var outcome = worker.upload(worker.segmentOf(job, SegmentNames.INITIALIZATION_SEGMENT_NAME));

    assertThat(outcome.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(InitializationSegmentMismatchMetric.count(meterRegistry)).isEqualTo(1);
    assertThat(responses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
    assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
  }

  @Test
  @DisplayName(
      "Should count each yield-to-seek and hold-back command when it reaches a connected worker's"
          + " stream")
  void shouldCountEachYieldToSeekAndHoldBackCommandWhenItReachesAConnectedWorkersStream() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(listener, registration(), collecting(responses));
    var target = runningTargetOf(sessions);

    sessions.yieldToSeek(target, Set.of(UUID.randomUUID()), Duration.ofSeconds(3));
    sessions.yieldToSeek(target, Set.of(), Duration.ofSeconds(3));
    sessions.holdBack(target, Map.of(UUID.randomUUID(), Duration.ofSeconds(30)));

    assertThat(responses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsSubsequence(
            EstablishWorkerSessionResponse.CommandCase.YIELD_TO_SEEK,
            EstablishWorkerSessionResponse.CommandCase.YIELD_TO_SEEK,
            EstablishWorkerSessionResponse.CommandCase.HOLD_BACK);
    assertThat(meterRegistry.counter("streamarr.streaming.seek_yield_commands").count())
        .isEqualTo(2);
    assertThat(meterRegistry.counter("streamarr.streaming.hold_back_commands").count())
        .isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should pause the listed job attempts for the hold limit or resume every paused one when the"
          + " server yields a worker to a seek")
  void shouldPauseTheListedJobAttemptsOrResumeEveryPausedOneWhenTheServerYieldsAWorkerToASeek() {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    ReportingWorker.connect(listener, registration, collecting(responses));
    var target = runningTargetOf(sessions);
    var jobAttemptId = UUID.randomUUID();
    var otherJobAttemptId = UUID.randomUUID();

    sessions.yieldToSeek(target, Set.of(jobAttemptId, otherJobAttemptId), Duration.ofMillis(3_500));
    sessions.yieldToSeek(target, Set.of(), Duration.ofMillis(3_500));

    var yields =
        responses.stream()
            .filter(EstablishWorkerSessionResponse::hasYieldToSeek)
            .map(EstablishWorkerSessionResponse::getYieldToSeek)
            .toList();
    assertThat(yields)
        .extracting(YieldToSeekCommand::getTarget, YieldToSeekCommand::getActionCase)
        .containsExactly(
            tuple(registration.getWorker(), YieldToSeekCommand.ActionCase.PAUSE),
            tuple(registration.getWorker(), YieldToSeekCommand.ActionCase.RESUME));
    assertThat(yields.getFirst().getPause().getJobAttemptIdsList())
        .containsExactlyInAnyOrder(toProto(jobAttemptId), toProto(otherJobAttemptId));
    assertThat(yields.getFirst().getPause().getHoldLimit())
        .extracting(DurationOrBuilder::getSeconds, DurationOrBuilder::getNanos)
        .containsExactly(3L, 500_000_000);
  }

  @Test
  @DisplayName(
      "Should hold the listed job attempts until their release times or release every held one"
          + " when the server holds a worker back")
  void shouldHoldTheListedJobAttemptsOrReleaseEveryHeldOneWhenTheServerHoldsAWorkerBack() {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    ReportingWorker.connect(listener, registration, collecting(responses));
    var target = runningTargetOf(sessions);
    var jobAttemptId = UUID.randomUUID();
    var otherJobAttemptId = UUID.randomUUID();

    sessions.holdBack(
        target,
        Map.of(jobAttemptId, Duration.ofMillis(30_250), otherJobAttemptId, Duration.ofSeconds(12)));
    sessions.holdBack(target, Map.of());

    var holdBacks =
        responses.stream()
            .filter(EstablishWorkerSessionResponse::hasHoldBack)
            .map(EstablishWorkerSessionResponse::getHoldBack)
            .toList();
    assertThat(holdBacks)
        .extracting(HoldBackCommand::getTarget, HoldBackCommand::getActionCase)
        .containsExactly(
            tuple(registration.getWorker(), HoldBackCommand.ActionCase.HOLD),
            tuple(registration.getWorker(), HoldBackCommand.ActionCase.RELEASE));
    assertThat(holdBacks.getFirst().getHold().getJobAttemptsList())
        .extracting(
            HeldBackJobAttempt::getJobAttemptId,
            held -> held.getReleaseAfter().getSeconds(),
            held -> held.getReleaseAfter().getNanos())
        .containsExactlyInAnyOrder(
            tuple(toProto(jobAttemptId), 30L, 250_000_000),
            tuple(toProto(otherJobAttemptId), 12L, 0));
  }

  @Test
  @DisplayName(
      "Should cap the hold limit at the longest that the worker schedules when the server yields a"
          + " worker to a seek for longer")
  void shouldCapTheHoldLimitAtTheLongestThatTheWorkerSchedulesWhenTheServerYieldsForLonger() {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(), collecting(responses));
    var target = runningTargetOf(sessions);

    sessions.yieldToSeek(
        target, Set.of(UUID.randomUUID()), Duration.ofNanos(Long.MAX_VALUE).plusNanos(1));

    var holdLimits =
        responses.stream()
            .filter(EstablishWorkerSessionResponse::hasYieldToSeek)
            .map(response -> response.getYieldToSeek().getPause().getHoldLimit())
            .toList();
    assertThat(holdLimits)
        .extracting(DurationOrBuilder::getSeconds, DurationOrBuilder::getNanos)
        .containsExactly(
            tuple(Long.MAX_VALUE / 1_000_000_000, (int) (Long.MAX_VALUE % 1_000_000_000)));
  }

  @Test
  @DisplayName(
      "Should cap each release time at the longest that the worker schedules when the server holds"
          + " a job attempt back for longer")
  void shouldCapEachReleaseTimeAtTheLongestThatTheWorkerSchedulesWhenTheServerHoldsBackForLonger() {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(), collecting(responses));
    var target = runningTargetOf(sessions);
    var heldLonger = UUID.randomUUID();
    var heldBriefly = UUID.randomUUID();

    sessions.holdBack(
        target,
        Map.of(
            heldLonger,
            Duration.ofNanos(Long.MAX_VALUE).plusNanos(1),
            heldBriefly,
            Duration.ofSeconds(30)));

    var held =
        responses.stream()
            .filter(EstablishWorkerSessionResponse::hasHoldBack)
            .flatMap(response -> response.getHoldBack().getHold().getJobAttemptsList().stream())
            .toList();
    assertThat(held)
        .extracting(
            HeldBackJobAttempt::getJobAttemptId,
            attempt -> attempt.getReleaseAfter().getSeconds(),
            attempt -> attempt.getReleaseAfter().getNanos())
        .containsExactlyInAnyOrder(
            tuple(
                toProto(heldLonger),
                Long.MAX_VALUE / 1_000_000_000,
                (int) (Long.MAX_VALUE % 1_000_000_000)),
            tuple(toProto(heldBriefly), 30L, 0));
  }

  @Test
  @DisplayName(
      "Should count no yield-to-seek or hold-back command when the worker's stream refuses it or no"
          + " worker runs the target")
  void shouldCountNoYieldToSeekOrHoldBackCommandWhenTheWorkersStreamRefusesIt() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    var observer = new CancellableObserver();
    ReportingWorker.connect(listener, registration(), observer);
    var target = runningTargetOf(sessions);
    observer.cancel();

    sessions.yieldToSeek(target, Set.of(UUID.randomUUID()), Duration.ofSeconds(3));
    sessions.holdBack(target, Map.of(UUID.randomUUID(), Duration.ofSeconds(30)));
    sessions.yieldToSeek(
        new ExecutionTargetId("no-such-worker"), Set.of(UUID.randomUUID()), Duration.ofSeconds(3));

    assertThat(meterRegistry.counter("streamarr.streaming.seek_yield_commands").count()).isZero();
    assertThat(meterRegistry.counter("streamarr.streaming.hold_back_commands").count()).isZero();
  }

  private static InProcessListener listenerMetering(SimpleMeterRegistry meterRegistry) {
    return InProcessListener.serving(
        InProcessListener.defaultSessions().meterRegistry(meterRegistry));
  }

  private static ExecutionTargetId runningTargetOf(WorkerSessions sessions) {
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    return sessions
        .runningExecutionTarget(
            reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel())
        .orElseThrow();
  }

  @Test
  @DisplayName(
      "Should credit a published media segment to the job attempt that uploaded it,"
          + " and no initialization segment, when the worker uploads both")
  void
      shouldCreditAPublishedMediaSegmentToItsJobAttemptAndNoInitializationSegmentWhenTheWorkerUploadsBoth() {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var worker =
        ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    assertThat(
            worker.upload(worker.segmentOf(job, SegmentNames.INITIALIZATION_SEGMENT_NAME)).isOk())
        .isTrue();
    assertThat(worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(7))).isOk())
        .isTrue();

    assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class))
        .containsExactly(
            MediaSegmentPublishedEvent.builder()
                .registration(reg(fromProto(job.getStreamSessionId())))
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel(job.getVariant().getVariantLabel())
                .segmentIndex(7)
                .executionTarget(
                    sessions
                        .runningExecutionTarget(
                            reg(fromProto(job.getStreamSessionId())),
                            job.getVariant().getVariantLabel())
                        .orElseThrow())
                .build());
  }

  @Test
  @DisplayName(
      "Should report each published media segment's production speed when the worker uploads it")
  void shouldReportEachPublishedMediaSegmentsProductionSpeedWhenTheWorkerUploadsIt() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    var worker =
        ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    assertThat(
            worker.upload(worker.segmentOf(job, SegmentNames.INITIALIZATION_SEGMENT_NAME)).isOk())
        .isTrue();
    assertThat(worker.upload(timedSegmentOf(worker, job)).isOk()).isTrue();

    var speed = productionSpeed(meterRegistry);
    assertThat(speed.count()).as("The initialization segment carries no timing").isOne();
    assertThat(speed.mean()).isEqualTo(3.0);
  }

  @Test
  @DisplayName(
      "Should start a reconnected worker's production speed afresh when its previous session"
          + " disconnected")
  void shouldStartAReconnectedWorkersProductionSpeedAfreshWhenItsPreviousSessionDisconnected() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    var worker =
        ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(worker.upload(timedSegmentOf(worker, job)).isOk()).isTrue();

    worker.disconnect();
    assertThat(productionSpeed(meterRegistry)).isNull();
    ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));

    assertThat(productionSpeed(meterRegistry)).isNotNull();
    assertThat(productionSpeed(meterRegistry).count()).isZero();
  }

  @Test
  @DisplayName("Should report no production speed when a media segment took no production time")
  void shouldReportNoProductionSpeedWhenAMediaSegmentTookNoProductionTime() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    var worker =
        ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    assertThat(worker.upload(timedSegmentOf(worker, job).setProductionTime(protoSeconds(0))).isOk())
        .isTrue();

    assertThat(productionSpeed(meterRegistry).count()).isZero();
  }

  @Test
  @DisplayName(
      "Should report no production speed when the worker disconnects during the publication")
  void shouldReportNoProductionSpeedWhenTheWorkerDisconnectsDuringThePublication() {
    var meterRegistry = new SimpleMeterRegistry();
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions().meterRegistry(meterRegistry).segmentStore(store));
    var sessions = listener.sessions();
    var worker =
        ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    store.publishNextAs(() -> {
      worker.disconnect();
      return SegmentPublication.PUBLISHED;
    });

    var outcome = worker.upload(timedSegmentOf(worker, job));

    assertThat(outcome.isOk()).isTrue();
    assertThat(productionSpeed(meterRegistry)).isNull();
  }

  @Test
  @DisplayName(
      "Should report each worker's playback slots and the slots in use when a job attempt runs")
  void shouldReportEachWorkersPlaybackSlotsAndTheSlotsInUseWhenAJobAttemptRuns() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener,
        registration().toBuilder().setAvailableSlots(2).build(),
        collecting(new CopyOnWriteArrayList<>()));

    assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isPresent();

    assertThat(workerGauge(meterRegistry, "streamarr.streaming.playback_slots")).isEqualTo(2);
    assertThat(workerGauge(meterRegistry, "streamarr.streaming.playback_slots_in_use")).isOne();
  }

  @Test
  @DisplayName("Should leave copies out of the playback slots in use when copies and an encode run")
  void shouldLeaveCopiesOutOfThePlaybackSlotsInUseWhenCopiesAndAnEncodeRun() {
    var meterRegistry = new SimpleMeterRegistry();
    var listener = listenerMetering(meterRegistry);
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener,
        registration(WORKER_ID, libx264Encoder()).toBuilder().setAvailableSlots(2).build(),
        collecting(new CopyOnWriteArrayList<>()));

    assertThat(sessions.dispatch(registered(remuxJob()), Optional.empty())).isPresent();
    assertThat(
            sessions.dispatch(
                registered(audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)),
                Optional.empty()))
        .isPresent();
    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.empty())).isPresent();

    assertThat(workerGauge(meterRegistry, "streamarr.streaming.playback_slots_in_use")).isOne();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName(
      "Should ignore a stale disconnect after the worker connection was replaced when managing a connection")
  void shouldIgnoreAStaleDisconnectAfterTheWorkerConnectionWasReplacedWhenManagingConnection() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var staleObserver = new CancellableObserver();
    var staleWorker = ReportingWorker.connect(listener, registration(), staleObserver);
    var freshResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(listener, registration(), collecting(freshResponses));

    // The stale connection's server-side cancellation races the replacement registration; its
    // late disconnect must not evict the fresh connection or its jobs.
    staleWorker.disconnect();

    assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should ignore a stale result after the worker connection was replaced when managing a connection")
  void shouldIgnoreAStaleResultAfterTheWorkerConnectionWasReplacedWhenManagingConnection() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var staleWorker = ReportingWorker.connect(listener, registration());
    ReportingWorker.connect(listener, registration(), collecting(new CopyOnWriteArrayList<>()));
    var replacementJob = variantJob();
    assertThat(sessions.dispatch(registered(replacementJob), Optional.empty())).isPresent();

    staleWorker.reportStopped(replacementJob.getJobAttemptId());

    assertThat(
            sessions.isRunning(
                reg(fromProto(replacementJob.getStreamSessionId())),
                replacementJob.getVariant().getVariantLabel()))
        .isTrue();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 99})
  @DisplayName(
      "Should occupy a slot without selecting an encoder when the overall mode is omitted or unknown")
  void shouldOccupyASlotWithoutSelectingAnEncoderWhenTheOverallModeIsOmittedOrUnknown(int mode) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var session = ReportingWorker.connect(listener, registration(WORKER_ID, 1));
    var decision = encodeJob("h264").getDecision().toBuilder().setModeValue(mode).build();
    var job = variantJob().toBuilder().setDecision(decision).build();

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, decision, Optional.empty())).isOne();
    assertThat(sessions.dispatch(registered(job), Optional.empty()))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.UnknownMode());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, decision, Optional.empty())).isZero();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, decision, Optional.empty()))
        .containsExactly(session.executionTarget());
    var next = registered(variantJob().toBuilder().setDecision(decision).build());
    assertThatThrownBy(() -> sessions.dispatch(next, Optional.empty()))
        .isInstanceOf(NoFreeJobSlotException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, VideoMode.VIDEO_MODE_COPY_VALUE, 99})
  @DisplayName(
      "Should select an encoder without checking bit depth when the video mode does not say encode")
  void shouldSelectAnEncoderWithoutCheckingBitDepthWhenTheVideoModeDoesNotSayEncode(int mode) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
    var job = encodeJob("h264").toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setModeValue(mode).setOutputBitDepth(10);

    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isOne();
    assertThat(sessions.dispatch(registered(job.build()), Optional.empty()))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
  }

  @Test
  @DisplayName(
      "Should count finite headroom but send a copy on a full worker when the copy has a pin")
  void shouldCountFiniteHeadroomButSendACopyOnAFullWorkerWhenTheCopyHasAPin() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var session = ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
    var target = session.executionTarget();
    var pin = WorkerVerifiedEncoderFixture.libx264();
    var copy = copyJob(copyVideo());

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isOne();
    assertThat(
            sessions.dispatch(
                registered(copy), Optional.of(WorkerVerifiedEncoderFixture.libx265())))
        .isEmpty();
    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.empty())).isPresent();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isZero();
    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .containsExactly(target);
    assertThat(sessions.dispatchTo(target, registered(copy), Optional.of(pin)))
        .isEqualTo(
            new JobDispatch.Dispatched(
                fromProto(copy.getJobAttemptId()), new VariantDispatch.Copy()));
  }

  @Test
  @DisplayName(
      "Should check a pin's features only in queries when a copy declares an explicit video encode")
  void shouldCheckAPinsFeaturesOnlyInQueriesWhenACopyDeclaresAnExplicitVideoEncode() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
    var pin = WorkerVerifiedEncoderFixture.libx264();
    var copy = copyJob(copyVideo().setMode(VideoMode.VIDEO_MODE_ENCODE).setOutputBitDepth(10));

    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isEmpty();
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isZero();
    assertThat(sessions.dispatch(registered(copy), Optional.of(pin)))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Copy());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1_VALUE,
        VideoCodecFamily.VIDEO_CODEC_FAMILY_H264_VALUE,
        99
      })
  @DisplayName(
      "Should honor the advertised hardware pin when the software flag or family contradicts it")
  void shouldHonorTheAdvertisedHardwarePinWhenTheSoftwareFlagOrFamilyContradictsIt(int family) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, av1Nvenc()));
    var pin = RemoteEncoderBackendMapper.workerVerifiedEncoder(av1Nvenc()).orElseThrow();
    var job = encodeJob("av1").toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true).setCodecFamilyValue(family);

    assertThat(sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pin)))
        .hasSize(1);
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pin)))
        .isOne();
    assertThat(sessions.dispatch(registered(job.build()), Optional.of(pin)))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(pin));
  }

  @Test
  @DisplayName(
      "Should keep the richer offer after a backend mismatch when the original pin lacks its extra feature")
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  void shouldKeepTheRicherOfferAfterABackendMismatchWhenTheOriginalPinLacksItsExtraFeature() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var offer =
        libx264Encoder().toBuilder().addEncodeFeatures(VIDEO_ENCODE_FEATURE_TEN_BIT).build();
    var session = ReportingWorker.connect(listener, registration(WORKER_ID, offer));
    var pin = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");
    assertThat(sessions.dispatch(registered(job), Optional.of(pin)))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(pin));

    session.reportStarted(nvencStarted(job.getJobAttemptId()));

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).advertised())
        .singleElement()
        .satisfies(encoder -> {
          assertThat(encoder.backend().encoder()).isEqualTo("libx264");
          assertThat(encoder.encodeFeatures())
              .containsExactly(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT);
        });
  }

  @Test
  @DisplayName("Should report the accepting worker's encoder when dispatching an encode")
  void shouldReportTheAcceptingWorkersEncoderWhenDispatchingAnEncode() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));

    var dispatched = sessions.dispatch(registered(encodeJob("h264")), Optional.empty());

    assertThat(dispatched)
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
  }

  @Test
  @DisplayName("Should report no encoder when dispatching a stream copy")
  void shouldReportNoEncoderWhenDispatchingAStreamCopy() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));

    var dispatched =
        sessions.dispatch(
            registered(variantJob().toBuilder().setDecision(streamCopyDecision()).build()),
            Optional.empty());

    assertThat(dispatched)
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Copy());
  }

  @Test
  @DisplayName(
      "Should dispatch a pinned encode to a worker only when it advertises the pinned"
          + " encoder backend")
  void shouldDispatchAPinnedEncodeToAWorkerOnlyWhenItAdvertisesThePinnedEncoderBackend() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var nvencResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var libx264WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
        collecting(nvencResponses));
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");

    assertThat(sessions.dispatch(registered(job), Optional.of(pinned))).isEmpty();

    ReportingWorker.connect(listener, registration(libx264WorkerId, libx264Encoder()));

    assertThat(sessions.dispatch(registered(job), Optional.of(pinned)))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
    assertThat(nvencResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should send a keyframe-verified pin to a worker only when it advertises the"
          + " encoder as keyframe-verified")
  void shouldSendAKeyframeVerifiedPinToAWorkerOnlyWhenItAdvertisesTheEncoderAsKeyframeVerified() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var unverifiedResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var verifiedWorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        collecting(unverifiedResponses));
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");

    assertThat(
            sessions.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isEmpty();
    assertThat(sessions.dispatch(registered(job), Optional.of(pinned))).isEmpty();

    var verifiedWorkerSessionId =
        ReportingWorker.connect(listener, registration(verifiedWorkerId, libx264Encoder()));

    assertThat(
            sessions.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .containsExactly(verifiedWorkerSessionId.executionTarget());
    assertThat(sessions.dispatch(registered(job), Optional.of(pinned)))
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
    assertThat(unverifiedResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should send a pin without keyframe verification to a worker only when it"
          + " advertises the same flag")
  void shouldSendAPinWithoutKeyframeVerificationToAWorkerOnlyWhenItAdvertisesTheSameFlag() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));

    var pinned = WorkerVerifiedEncoderFixture.libx264NotKeyframeVerified();

    assertThat(
            sessions.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isEmpty();
    assertThat(sessions.dispatch(registered(encodeJob("h264")), Optional.of(pinned))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should send a pinned encode to a named target only when the target advertises the pinned encoder")
  void shouldSendPinnedEncodeToNamedTargetOnlyWhenTargetAdvertisesPinnedEncoder() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var nvencResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var libx264WorkerId = UUID.randomUUID();
    var nvencTarget =
        ReportingWorker.connect(
                listener,
                registration(
                    WORKER_ID,
                    keyframeVerifiedHardwareEncoder(
                        VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
                collecting(nvencResponses))
            .executionTarget();
    var libx264Target =
        ReportingWorker.connect(listener, registration(libx264WorkerId, libx264Encoder()))
            .executionTarget();
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");

    assertThat(sessions.dispatchTo(nvencTarget, registered(job), Optional.of(pinned)))
        .isEqualTo(new JobDispatch.Refused(StartRefusal.INCOMPATIBLE));
    assertThat(sessions.dispatchTo(libx264Target, registered(job), Optional.of(pinned)))
        .isEqualTo(
            new JobDispatch.Dispatched(
                fromProto(job.getJobAttemptId()), new VariantDispatch.Encode(pinned)));
    assertThat(nvencResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should list only workers that advertise the pinned encoder backend when finding execution targets")
  void shouldListOnlyWorkersThatAdvertisePinnedEncoderBackendWhenFindingExecutionTargets() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var libx264WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")));
    var libx264WorkerSessionId =
        ReportingWorker.connect(listener, registration(libx264WorkerId, libx264Encoder()));

    var targets =
        sessions.eligibleWorkers(
            SOURCE_NAMESPACE_ID,
            encodeJob("h264").getDecision(),
            Optional.of(WorkerVerifiedEncoderFixture.libx264()));

    assertThat(targets).containsExactly(libx264WorkerSessionId.executionTarget());
    assertThat(
            sessions.eligibleWorkers(
                UUID.randomUUID(),
                encodeJob("h264").getDecision(),
                Optional.of(WorkerVerifiedEncoderFixture.libx264())))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should count a pinned encode's free slots on a worker only when it advertises"
          + " the pinned encoder backend")
  void shouldCountAPinnedEncodesFreeSlotsOnAWorkerOnlyWhenItAdvertisesThePinnedEncoderBackend() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var libx264WorkerId = UUID.randomUUID();
    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")));
    ReportingWorker.connect(listener, registration(libx264WorkerId, libx264Encoder()));
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var freeSlots =
        sessions.availableSlots(
            SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned));

    sessions.dispatch(registered(encodeJob("h264")), Optional.of(pinned));

    assertThat(freeSlots).isOne();
    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isZero();
    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.empty()))
        .isOne();
    assertThat(
            sessions.availableSlots(
                UUID.randomUUID(), encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isZero();
  }

  @Test
  @DisplayName(
      "Should withdraw the worker's encoder for the codec family when a start report names another backend")
  void shouldWithdrawWorkersEncoderForCodecFamilyWhenStartReportNamesAnotherBackend() {
    var encode = RunningEncode.dispatch();

    encode.worker().reportStarted(nvencStarted(encode.job().getJobAttemptId()));

    assertThat(
            encode
                .sessions()
                .eligibleWorkers(
                    SOURCE_NAMESPACE_ID,
                    encodeJob("h264").getDecision(),
                    Optional.of(WorkerVerifiedEncoderFixture.libx264())))
        .isEmpty();
    assertThat(encode.sessions().encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .doesNotContain("h264");
    assertThat(
            encode
                .sessions()
                .eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .containsExactly(encode.worker().executionTarget());
  }

  @Test
  @DisplayName(
      "Should stop every encode whose start report names another backend when the"
          + " worker's encoder was withdrawn")
  void shouldStopEveryEncodeWhoseStartReportNamesAnotherBackendWhenTheWorkersEncoderWasWithdrawn() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration(WORKER_ID, 2).toBuilder();
    registration.getCapabilitiesBuilder().addVideoEncoders(libx264Encoder());
    var worker = ReportingWorker.connect(listener, registration.build());
    var first = encodeJob("h264");
    var second = encodeJob("h264");
    assertThat(sessions.dispatch(registered(first), Optional.empty())).isPresent();
    assertThat(sessions.dispatch(registered(second), Optional.empty())).isPresent();

    worker.reportStarted(nvencStarted(first.getJobAttemptId()));
    worker.reportStarted(nvencStarted(second.getJobAttemptId()));

    assertThat(isRunning(sessions, first)).isFalse();
    assertThat(isRunning(sessions, second)).isFalse();
  }

  private static boolean isRunning(WorkerSessions sessions, VariantJob job) {
    return sessions.isRunning(
        reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel());
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when a start report naming another backend comes from another worker")
  void shouldKeepJobAttemptRunningWhenStartReportNamingAnotherBackendComesFromAnotherWorker() {
    var encode = RunningEncode.dispatch();
    var otherWorker =
        ReportingWorker.connect(
            encode.listener(), registration(UUID.randomUUID(), libx264Encoder()));

    otherWorker.reportStarted(nvencStarted(encode.job().getJobAttemptId()));

    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when a start report naming another backend comes from a replaced worker session")
  void shouldKeepJobAttemptRunningWhenStartReportNamingAnotherBackendComesFromReplacedSession() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var replaced = ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
    ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
    var job = encodeJob("h264");
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    replaced.reportStarted(nvencStarted(job.getJobAttemptId()));

    assertThat(isRunning(sessions, job)).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when a start report naming another backend names an unknown job attempt")
  void shouldKeepJobAttemptRunningWhenStartReportNamingAnotherBackendNamesUnknownJobAttempt() {
    var encode = RunningEncode.dispatch();

    encode.worker().reportStarted(nvencStarted(toProto(UUID.randomUUID())));

    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should publish an encode attempt's upload when its start report names the"
          + " dispatched encoder backend")
  void shouldPublishAnEncodeAttemptsUploadWhenItsStartReportNamesTheDispatchedEncoderBackend()
      throws Exception {
    var encode = RunningEncode.dispatch();

    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    var upload = encode.uploadInitializationSegment(published);
    try (var publication = BoundedTask.start(upload::complete)) {
      await().atMost(bound).until(publication::isWaiting);
      encode.worker().reportStarted(libx264Started(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound).isOk()).isTrue();
    }

    assertThat(published).isTrue();
    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should refuse an encode attempt's upload when it overtakes a start report"
          + " naming another backend")
  void shouldRefuseAnEncodeAttemptsUploadWhenItOvertakesAStartReportNamingAnotherBackend()
      throws Exception {
    var encode = RunningEncode.dispatch();
    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    var upload = encode.uploadInitializationSegment(published);
    try (var publication = BoundedTask.start(upload::complete)) {
      await().atMost(bound).until(publication::isWaiting);
      encode.worker().reportStarted(nvencStarted(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    assertThat(published).isFalse();
    assertThat(encode.isRunning()).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse an encode attempt's upload when its start report does not arrive in time")
  void shouldRefuseEncodeAttemptsUploadWhenItsStartReportDoesNotArriveInTime() {
    var encode =
        RunningEncode.dispatch(
            WorkerSessionServerConfiguration.builder()
                .startReportTimeout(Duration.ofMillis(50))
                .build());
    var published = new AtomicBoolean();

    assertThat(encode.publishInitializationSegment(published).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);

    assertThat(published).isFalse();
    assertThat(encode.isRunning()).isTrue();

    encode.worker().reportStarted(libx264Started(encode.job().getJobAttemptId()));
    assertThat(encode.publishInitializationSegment(published).isOk()).isTrue();
    assertThat(published).isTrue();
  }

  @Test
  @DisplayName("Should free the encode and wake playback when failure classification throws")
  void shouldFreeTheEncodeAndWakePlaybackWhenFailureClassificationThrows() throws Exception {
    var encode = RunningEncode.dispatch();
    var sessions = encode.sessions();
    var job = encode.job();
    var stream = fromProto(job.getStreamSessionId());
    var published = new AtomicBoolean();
    var bound = Duration.ofSeconds(5);
    var failure = new IllegalStateException("classification failed");
    // The upload's bytes wake the variant, so the wake is taken after them.
    var upload = encode.uploadInitializationSegment(published);
    try (var wake =
            sessions
                .heldSegmentRequests()
                .nextWake(reg(stream), job.getVariant().getVariantLabel());
        var publication = BoundedTask.start(upload::complete)) {
      await().atMost(bound).until(publication::isWaiting);
      var failed = mock(JobAttemptFailed.class);
      when(failed.getJobAttemptId()).thenReturn(job.getJobAttemptId());
      when(failed.getFailure())
          .thenAnswer(_ -> {
            assertThat(publication.await(bound).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(wake.await(Duration.ZERO)).isFalse();
            throw failure;
          });

      assertThatThrownBy(() -> encode.worker().reportFailed(failed)).isSameAs(failure);
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(published).isFalse();
      assertThat(encode.isRunning()).isFalse();
      assertThat(sessions.terminalFailure(reg(stream), job.getVariant().getVariantLabel()))
          .isEmpty();
      assertThat(encode.events().getEventsOfType(TerminalTranscodeFailureEvent.class)).isEmpty();
      encode.worker().reportStopped(job.getJobAttemptId());
      assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    } finally {
      sessions.close();
    }
  }

  @Test
  @DisplayName(
      "Should release a held upload without waiting for the start report when the encode attempt stops")
  void shouldReleaseHeldUploadWithoutWaitingForStartReportWhenEncodeAttemptStops()
      throws Exception {
    var encode =
        RunningEncode.dispatch(
            WorkerSessionServerConfiguration.builder()
                .startReportTimeout(Duration.ofMinutes(5))
                .build());

    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    var upload = encode.uploadInitializationSegment(published);
    try (var publication = BoundedTask.start(upload::complete)) {
      await().atMost(bound).until(publication::isWaiting);
      encode
          .sessions()
          .stopVariant(
              reg(fromProto(encode.job().getStreamSessionId())),
              encode.job().getVariant().getVariantLabel(),
              fromProto(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    encode.worker().reportStarted(libx264Started(encode.job().getJobAttemptId()));
    assertThat(encode.publishInitializationSegment(published).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(published).isFalse();
    assertThat(encode.isRunning()).isFalse();
  }

  @Test
  @DisplayName(
      "Should release a held upload without waiting for the start report when the worker disconnects")
  void shouldReleaseHeldUploadWithoutWaitingForStartReportWhenWorkerDisconnects() throws Exception {
    var encode =
        RunningEncode.dispatch(
            WorkerSessionServerConfiguration.builder()
                .startReportTimeout(Duration.ofMinutes(5))
                .build());

    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    var upload = encode.uploadInitializationSegment(published);
    try (var publication = BoundedTask.start(upload::complete)) {
      await().atMost(bound).until(publication::isWaiting);
      encode.worker().disconnect();

      assertThat(publication.await(bound).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }
  }

  @Test
  @DisplayName(
      "Should release a held upload without waiting for the start report when the worker finishes the attempt")
  void shouldReleaseHeldUploadWithoutWaitingForStartReportWhenWorkerFinishesAttempt()
      throws Exception {
    var encode =
        RunningEncode.dispatch(
            WorkerSessionServerConfiguration.builder()
                .startReportTimeout(Duration.ofMinutes(5))
                .build());

    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    var upload = encode.uploadInitializationSegment(published);
    try (var publication = BoundedTask.start(upload::complete)) {
      await().atMost(bound).until(publication::isWaiting);
      encode.worker().reportStopped(encode.job().getJobAttemptId());

      assertThat(publication.await(bound).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }
  }

  private static JobAttemptStarted libx264Started(Uuid jobAttemptId) {
    return JobAttemptStarted.newBuilder()
        .setJobAttemptId(jobAttemptId)
        .setEncoderBackend(libx264Encoder().getBackend())
        .build();
  }

  private static JobAttemptStarted nvencStarted(Uuid jobAttemptId) {
    return JobAttemptStarted.newBuilder()
        .setJobAttemptId(jobAttemptId)
        .setEncoderBackend(
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc").getBackend())
        .build();
  }

  @Builder
  private record RunningEncode(
      InProcessListener listener,
      WorkerSessions sessions,
      ScriptedSegmentStore store,
      ReportingWorker worker,
      VariantJob job,
      CapturingEventPublisher events) {

    private static RunningEncode dispatch() {
      return dispatch(WorkerSessionServerConfiguration.builder().build());
    }

    private static RunningEncode dispatch(WorkerSessionServerConfiguration configuration) {
      var store = new ScriptedSegmentStore();
      var events = new CapturingEventPublisher();
      var listener =
          InProcessListener.serving(
              InProcessListener.defaultSessions()
                  .configuration(configuration)
                  .segmentStore(store)
                  .eventPublisher(events));
      var sessions = listener.sessions();
      var worker = ReportingWorker.connect(listener, registration(WORKER_ID, libx264Encoder()));
      var job = encodeJob("h264");
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
      return RunningEncode.builder()
          .listener(listener)
          .sessions(sessions)
          .store(store)
          .worker(worker)
          .job(job)
          .events(events)
          .build();
    }

    private boolean isRunning() {
      return sessions.isRunning(
          reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel());
    }

    /** Sends the initialization segment's bytes; completing the upload publishes into the flag. */
    private ReportingWorker.SegmentUpload uploadInitializationSegment(AtomicBoolean published) {
      store.publishNextAs(() -> {
        published.set(true);
        return SegmentPublication.PUBLISHED;
      });
      var upload =
          worker.startUpload(worker.segmentOf(job, SegmentNames.INITIALIZATION_SEGMENT_NAME));
      upload.sendData();
      return upload;
    }

    private Status publishInitializationSegment(AtomicBoolean published) {
      return uploadInitializationSegment(published).complete();
    }
  }

  private static WorkerVerifiedVideoEncoder libx264Encoder() {
    return softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264").toBuilder()
        .setKeyframeVerified(true)
        .build();
  }

  private static WorkerRegistration registrationListingProbeVersion(
      UUID workerId, int probeVersion) {
    var registration = registration(workerId, 1).toBuilder();
    registration.getCapabilitiesBuilder().addProbeVersions(probeVersion);
    return registration.build();
  }

  private static WorkerRegistration registrationListingAudioRenditions(
      UUID workerId, int probeVersion) {
    var registration = registrationListingProbeVersion(workerId, probeVersion).toBuilder();
    registration.getCapabilitiesBuilder().addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS);
    return registration.build();
  }

  private static WorkerRegistration registrationSupporting(
      UUID workerId, WorkerCapabilities.Builder copySupport) {
    var registration = registration(workerId, 1).toBuilder();
    registration.getCapabilitiesBuilder().mergeFrom(copySupport.build());
    return registration.build();
  }

  private static WorkerCapabilities.Builder plannedOutputSupport() {
    return WorkerCapabilities.newBuilder()
        .addVideoCopyFeatures(VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT);
  }

  private static VariantJob copyJob(VideoDecision.Builder video) {
    return variantJob().toBuilder()
        .setDecision(
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
                .setVideo(video))
        .build();
  }

  private static VideoDecision.Builder copyVideo() {
    return VideoDecision.newBuilder()
        .setMode(VideoMode.VIDEO_MODE_COPY)
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC);
  }

  private static VideoDecision.Builder pqCopy() {
    return copyVideo()
        .setOutputDynamicRange(
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_PQ)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance()));
  }

  private static VideoDynamicRange sdrRange() {
    return VideoDynamicRange.newBuilder()
        .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_SDR)
        .setHdr10Plus(Presence.PRESENCE_ABSENT)
        .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance())
        .build();
  }

  private static DolbyVisionOutput dolbyVisionOutput(DolbyVisionSampleEntry sampleEntry) {
    return DolbyVisionOutput.newBuilder()
        .setProfile(8)
        .setLevel(6)
        .setBaseLayerCompatibilityId(1)
        .setSampleEntry(sampleEntry)
        .build();
  }

  private static WorkerRegistration libx264RegistrationListingProbeVersion(
      UUID workerId, int probeVersion) {
    var registration = registration(workerId, libx264Encoder()).toBuilder();
    registration.getCapabilitiesBuilder().addProbeVersions(probeVersion);
    return registration.build();
  }

  private static TranscodeDecision h264EncodeNaming(AudioChannelLayout layout) {
    return encodeJob("h264").getDecision().toBuilder()
        .setAudio(
            AudioDecision.newBuilder()
                .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
                .setCodec("aac")
                .setChannelLayout(layout))
        .build();
  }

  private static VariantJob remuxJob() {
    return variantJob().toBuilder().setDecision(streamCopyDecision()).build();
  }

  // The video is copied, so the job needs no video encoder.
  private static VariantJob audioEncodeJob(AudioChannelLayout layout) {
    return variantJob().toBuilder()
        .setDecision(
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE)
                .setVideo(
                    VideoDecision.newBuilder()
                        .setMode(VideoMode.VIDEO_MODE_COPY)
                        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264))
                .setAudio(
                    AudioDecision.newBuilder()
                        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
                        .setCodec("flac")
                        .setChannelLayout(layout)))
        .build();
  }

  private static VariantJob renditionsJob(AudioChannelLayout encodedLayout) {
    var copiedTrack =
        AudioDecision.newBuilder()
            .setMode(AudioMode.AUDIO_MODE_COPY)
            .setCodec("flac")
            .setChannels(2);
    var encodedTrack =
        AudioDecision.newBuilder()
            .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
            .setCodec("flac")
            .setChannelLayout(encodedLayout);
    return variantJob().toBuilder()
        .setDecision(
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE)
                .setVideo(
                    VideoDecision.newBuilder()
                        .setMode(VideoMode.VIDEO_MODE_COPY)
                        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264))
                .setAudioRenditions(
                    AudioRenditions.newBuilder()
                        .setDefaultTrackStreamIndex(1)
                        .putRenditionsByStreamIndex(
                            1, AudioRendition.newBuilder().setDecision(copiedTrack).build())
                        .putRenditionsByStreamIndex(
                            2, AudioRendition.newBuilder().setDecision(encodedTrack).build())))
        .build();
  }

  private static VariantJob encodeJob(String videoCodecFamily) {
    return variantJob().toBuilder()
        .setDecision(
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
                .setVideo(
                    VideoDecision.newBuilder()
                        .setMode(VideoMode.VIDEO_MODE_ENCODE)
                        .setCodecFamily(
                            VideoCodecFamily.valueOf(
                                "VIDEO_CODEC_FAMILY_"
                                    + videoCodecFamily.toUpperCase(Locale.ROOT)))))
        .build();
  }

  // java.time.Duration and the protobuf Duration share a simple name.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration protoSeconds(long seconds) {
    return com.google.protobuf.Duration.newBuilder().setSeconds(seconds).build();
  }

  private static SegmentUploadMetadata.Builder timedSegmentOf(
      ReportingWorker worker, VariantJob job) {
    return worker
        .segmentOf(job, SegmentNames.mediaSegmentName(0))
        .setMediaDuration(protoSeconds(6))
        .setProductionTime(protoSeconds(2));
  }

  private static DistributionSummary productionSpeed(SimpleMeterRegistry meterRegistry) {
    return meterRegistry
        .find("streamarr.streaming.production_speed")
        .tag("worker", WORKER_ID.toString())
        .summary();
  }

  private static double workerGauge(SimpleMeterRegistry meterRegistry, String name) {
    return meterRegistry.get(name).tag("worker", WORKER_ID.toString()).gauge().value();
  }

  private static final class CancellableObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private boolean cancelled;

    private void cancel() {
      cancelled = true;
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      if (cancelled) {
        throw Status.CANCELLED.withDescription("call already cancelled").asRuntimeException();
      }
    }

    @Override
    public void onError(Throwable throwable) {
      cancelled = true;
    }

    @Override
    public void onCompleted() {
      cancelled = true;
    }
  }

  private static final class BlockingAcceptanceObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final CountDownLatch acceptanceReached = new CountDownLatch(1);
    private final CountDownLatch acceptanceRelease = new CountDownLatch(1);
    private final List<EstablishWorkerSessionResponse> sent = new CopyOnWriteArrayList<>();

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      if (!value.hasSessionAccepted()) {
        sent.add(value);
        return;
      }
      acceptanceReached.countDown();
      try {
        assertThat(acceptanceRelease.await(10, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }

      sent.add(value);
    }

    @Override
    public void onError(Throwable throwable) {
      throw new AssertionError("Worker registration should remain connected", throwable);
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("Worker registration should remain connected");
    }
  }

  private static final class RejectingAcceptanceObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final CountDownLatch acceptanceReached = new CountDownLatch(1);
    private final CountDownLatch acceptanceRelease;

    RejectingAcceptanceObserver() {
      this(new CountDownLatch(0));
    }

    private RejectingAcceptanceObserver(CountDownLatch acceptanceRelease) {
      this.acceptanceRelease = acceptanceRelease;
    }

    // Rejects the acceptance only once the test releases it.
    static RejectingAcceptanceObserver held() {
      return new RejectingAcceptanceObserver(new CountDownLatch(1));
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      if (!value.hasSessionAccepted()) {
        return;
      }

      acceptanceReached.countDown();
      try {
        assertThat(acceptanceRelease.await(10, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }

      throw Status.CANCELLED.withDescription("acknowledgement rejected").asRuntimeException();
    }

    @Override
    public void onError(Throwable ignored) {
      // Rejection is expressed synchronously from onNext.
    }

    @Override
    public void onCompleted() {
      // Rejection is expressed synchronously from onNext.
    }
  }

  private record BlockingCloseObserver(CountDownLatch closing, CountDownLatch continueClosing)
      implements StreamObserver<EstablishWorkerSessionResponse> {

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      assertThat(value.hasSessionAccepted()).isTrue();
    }

    @Override
    public void onError(Throwable throwable) {
      closing.countDown();
      try {
        if (!continueClosing.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Timed out waiting to finish replacement close");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("Replaced worker should fail instead of completing");
    }
  }
}
