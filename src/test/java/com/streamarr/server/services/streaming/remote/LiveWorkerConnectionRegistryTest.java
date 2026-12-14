package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.hardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.softwareEncoderAskedFor;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.svtAv1Encoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_HLG;
import static com.streamarr.transcode.v1.CompatibleBase.COMPATIBLE_BASE_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_HLG;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.DurationOrBuilder;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.server.services.streaming.remote.Av1EncodeCase.Picture;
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
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.Presence;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
  @DisplayName("Should reject a registry when its event publisher is missing")
  void shouldRejectRegistryWhenItsEventPublisherIsMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().build();
    var meters = new SimpleMeterRegistry();
    var held = new HeldSegmentRequests(meters);

    assertThatNullPointerException()
        .isThrownBy(
            () ->
                WorkerServices.builder()
                    .configuration(configuration)
                    .meterRegistry(meters)
                    .heldRequests(held)
                    .build())
        .withMessageContaining("eventPublisher");
  }

  @Test
  @DisplayName("Should reject a registry when its configuration is missing")
  void shouldRejectRegistryWhenItsConfigurationIsMissing() {
    var meterRegistry = new SimpleMeterRegistry();
    var heldRequests = new HeldSegmentRequests(new SimpleMeterRegistry());

    assertThatNullPointerException()
        .isThrownBy(
            () ->
                WorkerServices.builder()
                    .eventPublisher(new CapturingEventPublisher())
                    .configuration(null)
                    .meterRegistry(meterRegistry)
                    .heldRequests(heldRequests)
                    .build())
        .withMessageContaining("configuration");
  }

  @Test
  @DisplayName("Should reject a registry when its meter registry is missing")
  void shouldRejectRegistryWhenItsMeterRegistryIsMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().build();
    var heldRequests = new HeldSegmentRequests(new SimpleMeterRegistry());

    assertThatNullPointerException()
        .isThrownBy(
            () ->
                WorkerServices.builder()
                    .eventPublisher(new CapturingEventPublisher())
                    .configuration(configuration)
                    .meterRegistry(null)
                    .heldRequests(heldRequests)
                    .build())
        .withMessageContaining("meterRegistry");
  }

  @Test
  @DisplayName("Should reject a registry when its held segment requests are missing")
  void shouldRejectRegistryWhenItsHeldSegmentRequestsAreMissing() {
    var configuration = WorkerSessionServerConfiguration.builder().build();
    var meterRegistry = new SimpleMeterRegistry();

    assertThatNullPointerException()
        .isThrownBy(
            () ->
                WorkerServices.builder()
                    .eventPublisher(new CapturingEventPublisher())
                    .configuration(configuration)
                    .meterRegistry(meterRegistry)
                    .heldRequests(null)
                    .build())
        .withMessageContaining("heldRequests");
  }

  @Test
  @DisplayName("Should wake the requests held on a variant when a segment of it is published")
  void shouldWakeRequestsHeldOnVariantWhenSegmentOfItIsPublished() throws Exception {
    var held = HeldVariant.dispatch();

    held.publish(() -> SegmentPublication.PUBLISHED);

    assertThat(held.wake().await(Duration.ZERO)).isTrue();
  }

  @Test
  @DisplayName(
      "Should wake the requests held on a variant when its job attempt's initialization segment is refused")
  void shouldWakeRequestsHeldOnVariantWhenItsJobAttemptsInitializationSegmentIsRefused()
      throws Exception {
    var held = HeldVariant.dispatch();

    held.publish(() -> SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS);

    assertThat(held.wake().await(Duration.ZERO)).isTrue();
    assertThat(held.isRunning()).isFalse();
  }

  // A held request re-checks its stall deadline and its stream session's access on each pass, so
  // progress on a long merged segment must start a pass before the deadline or idle timeout.
  @Test
  @DisplayName("Should wake the requests held on a variant when its job attempt reports progress")
  void shouldWakeRequestsHeldOnVariantWhenItsJobAttemptReportsProgress() throws Exception {
    var held = HeldVariant.dispatch();

    held.registry()
        .reports
        .reportProgress(
            WORKER_ID,
            held.workerSessionId(),
            JobAttemptProgress.newBuilder().setJobAttemptId(held.job().getJobAttemptId()).build());

    assertThat(held.wake().await(Duration.ZERO)).isTrue();
  }

  // A woken request takes the session lock and measures the stall deadline at once, so the
  // progress must reach the stall clock before the wake releases the request.
  @Test
  @DisplayName(
      "Should publish a job attempt's progress before it wakes the requests held on its variant")
  void shouldPublishAJobAttemptsProgressBeforeItWakesTheRequestsHeldOnItsVariant() {
    var heldRequests = new HeldSegmentRequests(new SimpleMeterRegistry());
    var job = variantJob();
    var wake =
        heldRequests.nextWake(
            fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel());
    var wokenAtPublish = new ArrayList<Boolean>();
    var registry =
        WorkerServices.builder()
            .eventPublisher(
                event -> {
                  if (event instanceof JobAttemptProgressedEvent) {
                    wokenAtPublish.add(hasFired(wake));
                  }
                })
            .configuration(WorkerSessionServerConfiguration.builder().build())
            .meterRegistry(new SimpleMeterRegistry())
            .heldRequests(heldRequests)
            .build();
    var workerSessionId =
        registry.connections.register(WORKER_ID, registration(), new CancellableObserver());
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();

    registry.reports.reportProgress(
        WORKER_ID,
        workerSessionId,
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
    var otherSessionUpload = uploadMetadata(UUID.randomUUID(), held.worker(), held.job());

    var outcome =
        held.registry()
            .uploads
            .publishIfAuthorized(WORKER_ID, otherSessionUpload, () -> SegmentPublication.PUBLISHED);

    assertThat(outcome).isEmpty();
    assertThat(held.wake().await(Duration.ZERO)).isFalse();
  }

  @Test
  @DisplayName(
      "Should wake the requests held on a variant once its job attempt ends and no longer runs")
  void shouldWakeRequestsHeldOnVariantOnceItsJobAttemptEndsAndNoLongerRuns() throws Exception {
    var held = HeldVariant.dispatch();

    held.registry()
        .reports
        .endReportedJobAttempt(
            WORKER_ID, held.workerSessionId(), fromProto(held.job().getJobAttemptId()));

    assertThat(held.wake().await(Duration.ZERO)).isTrue();
    assertThat(held.isRunning()).isFalse();
  }

  @Test
  @DisplayName("Should leave the replacement's slot and waiters alone when a stop arrives twice")
  void shouldLeaveTheReplacementsSlotAndWaitersAloneWhenAStopArrivesTwice() throws Exception {
    var held = new HeldSegmentRequests(new SimpleMeterRegistry());
    var registry = LiveWorkerConnectionRegistryFixture.registryWaking(held);
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), collecting(responses));
    var first = encodeJob("h264");
    var sessionId = fromProto(first.getStreamSessionId());
    var label = first.getVariant().getVariantLabel();
    assertThat(registry.placement.dispatch(first, Optional.empty())).isPresent();
    var firstId = fromProto(first.getJobAttemptId());
    assertThat(registry.control.stopVariant(sessionId, label, firstId)).isTrue();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    var replacement = first.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(registry.placement.dispatch(replacement, Optional.empty())).isPresent();

    try (var wake = held.nextWake(sessionId, label)) {
      assertThat(registry.control.stopVariant(sessionId, label, firstId)).isFalse();
      var replacementId = fromProto(replacement.getJobAttemptId());
      assertThat(registry.control.stopVariant(UUID.randomUUID(), label, replacementId)).isFalse();
      assertThat(registry.control.stopVariant(sessionId, "480p", replacementId)).isFalse();

      assertThat(wake.await(Duration.ZERO)).isFalse();
      assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
      assertThat(registry.control.isRunning(sessionId, label)).isTrue();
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
    var registry = encode.registry();
    var job = encode.job();
    var sessionId = fromProto(job.getStreamSessionId());
    var label = job.getVariant().getVariantLabel();
    var attemptId = fromProto(job.getJobAttemptId());

    assertThat(registry.control.stopVariant(UUID.randomUUID(), label, attemptId)).isFalse();
    assertThat(registry.control.stopVariant(sessionId, "480p", attemptId)).isFalse();
    assertThat(registry.control.stopVariant(sessionId, label, UUID.randomUUID())).isFalse();

    assertThat(encode.isRunning()).isTrue();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    registry.reports.checkReportedEncoderBackend(
        WORKER_ID, encode.workerSessionId(), nvencStarted(job.getJobAttemptId()));
    assertThat(encode.isRunning()).isFalse();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName("Should keep the new copy running when a late stop follows a worker reconnect")
  void shouldKeepTheNewCopyRunningWhenALateStopFollowsAWorkerReconnect() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(WORKER_ID, registration(), new CancellableObserver());
    var first = remuxJob();
    var sessionId = fromProto(first.getStreamSessionId());
    var label = first.getVariant().getVariantLabel();
    assertThat(registry.placement.dispatch(first, Optional.empty())).isPresent();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(WORKER_ID, registration(), collecting(responses));
    var replacement = first.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(registry.placement.dispatch(replacement, Optional.empty())).isPresent();

    assertThat(registry.control.stopVariant(sessionId, label, fromProto(first.getJobAttemptId())))
        .isFalse();

    assertThat(registry.control.isRunning(sessionId, label)).isTrue();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    assertThat(responses).noneMatch(EstablishWorkerSessionResponse::hasStopVariant);
    assertThat(
            registry.control.stopVariant(
                sessionId, label, fromProto(replacement.getJobAttemptId())))
        .isTrue();
    assertThat(responses.getLast().getStopVariant().getJobAttemptId())
        .isEqualTo(replacement.getJobAttemptId());
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName("Should wake the requests held on a variant when the server stops its job attempt")
  void shouldWakeRequestsHeldOnVariantWhenServerStopsItsJobAttempt() throws Exception {
    var held = HeldVariant.dispatch();

    held.registry()
        .control
        .stopVariant(
            held.sessionId(),
            held.job().getVariant().getVariantLabel(),
            fromProto(held.job().getJobAttemptId()));

    assertThat(held.wake().await(Duration.ZERO)).isTrue();
    assertThat(held.isRunning()).isFalse();
  }

  @Test
  @DisplayName("Should wake the requests held on a variant when its worker disconnects")
  void shouldWakeRequestsHeldOnVariantWhenItsWorkerDisconnects() throws Exception {
    var held = HeldVariant.dispatch();

    held.registry().connections.disconnect(WORKER_ID, held.workerSessionId());

    assertThat(held.wake().await(Duration.ZERO)).isTrue();
    assertThat(held.isRunning()).isFalse();
  }

  @Test
  @DisplayName(
      "Should name the worker that runs a variant's job attempt until the job attempt stops")
  void shouldNameTheWorkerThatRunsAVariantsJobAttemptUntilTheJobAttemptStops() {
    var held = HeldVariant.dispatch();
    var variantLabel = held.job().getVariant().getVariantLabel();
    var runningTarget =
        held.registry().control.runningExecutionTarget(held.sessionId(), variantLabel);

    held.registry()
        .control
        .stopVariant(held.sessionId(), variantLabel, fromProto(held.job().getJobAttemptId()));

    assertThat(runningTarget).contains(new ExecutionTargetId(held.workerSessionId().toString()));
    assertThat(held.registry().control.runningExecutionTarget(held.sessionId(), variantLabel))
        .isEmpty();
  }

  // A variant job running on a registered worker, with the wake that its held requests took.
  @Builder
  private record HeldVariant(
      WorkerServices registry,
      UUID workerSessionId,
      WorkerIdentity worker,
      VariantJob job,
      HeldSegmentRequests.Wake wake) {

    private static HeldVariant dispatch() {
      var heldRequests = new HeldSegmentRequests(new SimpleMeterRegistry());
      var registry = LiveWorkerConnectionRegistryFixture.registryWaking(heldRequests);
      var workerRegistration = registration();
      var workerSessionId =
          registry.connections.register(WORKER_ID, workerRegistration, new CancellableObserver());
      var job = variantJob();
      assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
      return HeldVariant.builder()
          .registry(registry)
          .workerSessionId(workerSessionId)
          .worker(workerRegistration.getWorker())
          .job(job)
          .wake(
              heldRequests.nextWake(
                  fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel()))
          .build();
    }

    private UUID sessionId() {
      return fromProto(job.getStreamSessionId());
    }

    private boolean isRunning() {
      return registry.control.isRunning(sessionId(), job.getVariant().getVariantLabel());
    }

    private void publish(Supplier<SegmentPublication> publication) {
      assertThat(
              registry.uploads.publishIfAuthorized(
                  WORKER_ID, uploadMetadata(workerSessionId, worker, job), publication))
          .isPresent();
    }
  }

  @Test
  @DisplayName("Should send seek and hold commands while the worker publishes a segment")
  void shouldSendSeekAndHoldCommandsWhileWorkerPublishesSegment() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var registration = registration();
    var session = registry.connections.register(WORKER_ID, registration, collecting(responses));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    var target = new ExecutionTargetId(session.toString());
    var attempt = fromProto(job.getJobAttemptId());
    var metadata = uploadMetadata(session, registration.getWorker(), job);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      registry.uploads.publishIfAuthorized(
          WORKER_ID,
          metadata,
          () -> {
            CompletableFuture.runAsync(
                    () -> {
                      registry.control.yieldToSeek(target, Set.of(attempt), Duration.ofSeconds(3));
                      registry.control.holdBack(target, Map.of(attempt, Duration.ofSeconds(3)));
                    },
                    executor)
                .orTimeout(2, TimeUnit.SECONDS)
                .join();
            return SegmentPublication.PUBLISHED;
          });
    }

    assertThat(responses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT,
            EstablishWorkerSessionResponse.CommandCase.YIELD_TO_SEEK,
            EstablishWorkerSessionResponse.CommandCase.HOLD_BACK);
  }

  @Test
  @DisplayName("Should send a job attempt only once when two workers compete for its assignment")
  void shouldSendAJobAttemptOnlyOnceWhenTwoWorkersCompeteForItsAssignment() throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new GatedDispatchObserver();
    var first = registry.connections.register(WORKER_ID, registration(), observer);
    var spare = UUID.randomUUID();
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var second =
        registry.connections.register(spare, registration(spare, 1), collecting(responses));
    var target = new ExecutionTargetId(first.toString());
    var other = new ExecutionTargetId(second.toString());
    var job = variantJob();

    try (var sending =
            BoundedTask.start(() -> registry.placement.dispatchTo(target, job, Optional.empty()));
        var competing =
            BoundedTask.start(
                () -> {
                  assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
                  return registry.placement.dispatchTo(other, job, Optional.empty());
                })) {
      try {
        await("the competing dispatch to finish while the first start is gated")
            .atMost(3, TimeUnit.SECONDS)
            .until(() -> competing.isDone() && sending.isAwaitingALatchWithDeadline());
        assertThat(competing.await(Duration.ZERO)).isEmpty();
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5))).isPresent();
    }

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();
    assertThat(responses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    assertThat(
            registry.reports.endReportedJobAttempt(spare, second, fromProto(job.getJobAttemptId())))
        .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
    assertThat(registry.control.runningExecutionTarget(fromProto(job.getStreamSessionId()), "720p"))
        .contains(target);
  }

  @Test
  @DisplayName("Should ignore the first worker's reports when dispatch continued on another worker")
  void shouldIgnoreTheFirstWorkersReportsWhenDispatchContinuedOnAnotherWorker() throws Exception {
    var events = new CapturingEventPublisher();
    var registry =
        WorkerServices.builder()
            .configuration(WorkerSessionServerConfiguration.builder().build())
            .meterRegistry(new SimpleMeterRegistry())
            .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
            .eventPublisher(events)
            .build();
    var hardware =
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
    var observer = new GatedDispatchObserver();
    var first = registry.connections.register(WORKER_ID, hardware, observer);
    var spare = UUID.randomUUID();
    var software = registration(spare, libx264Encoder());
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var second = registry.connections.register(spare, software, collecting(responses));
    var job = encodeJob("h264");
    var replacement = new BlockingAcceptanceObserver();
    replacement.reject = true;
    var bound = Duration.ofSeconds(5);

    try (var sending =
        BoundedTask.start(() -> registry.placement.dispatch(job, Optional.empty()))) {
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
      try (var replacing =
          BoundedTask.start(
              () -> registry.connections.register(WORKER_ID, hardware, replacement))) {
        try {
          assertThat(replacement.acceptanceReached.await(5, TimeUnit.SECONDS)).isTrue();
          observer.dispatchRelease.countDown();
          assertThat(sending.await(bound))
              .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
        } finally {
          replacement.acceptanceRelease.countDown();
        }

        assertThatThrownBy(() -> replacing.await(bound)).isInstanceOf(IllegalStateException.class);
      }
    }

    assertThat(responses.getLast().getStartVariant().getJob())
        .isEqualTo(softwareEncoderAskedFor(job));
    var id = job.getJobAttemptId();
    registry.reports.checkReportedEncoderBackend(WORKER_ID, first, nvencStarted(id));
    registry.reports.reportProgress(
        WORKER_ID, first, JobAttemptProgress.newBuilder().setJobAttemptId(id).build());
    assertThat(
            registry.uploads.authorizesUpload(
                WORKER_ID, uploadMetadata(first, hardware.getWorker(), job)))
        .isFalse();
    var completed = JobAttemptCompleted.newBuilder().setJobAttemptId(id).build();
    assertThat(registry.reports.completeReportedJobAttempt(WORKER_ID, first, completed))
        .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
    var failed = JobAttemptFailed.newBuilder().setJobAttemptId(id).build();
    assertThat(registry.reports.failJobAttempt(WORKER_ID, first, failed))
        .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
    assertThat(events.getEventsOfType(JobAttemptProgressedEvent.class)).isEmpty();
    assertThat(events.getEventsOfType(JobAttemptCompletedEvent.class)).isEmpty();

    registry.reports.checkReportedEncoderBackend(spare, second, libx264Started(id));
    var metadata = uploadMetadata(second, software.getWorker(), job);
    assertThat(
            registry.uploads.publishIfAuthorized(
                spare, metadata, () -> SegmentPublication.PUBLISHED))
        .contains(SegmentPublication.PUBLISHED);
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName("Should admit the upload and confirm the encoder when both arrive during the send")
  void shouldAdmitTheUploadAndConfirmTheEncoderWhenBothArriveDuringTheSend() throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var worker = registration(WORKER_ID, libx264Encoder());
    var observer = new GatedDispatchObserver();
    var session = registry.connections.register(WORKER_ID, worker, observer);
    var job = encodeJob("h264");
    var upload = uploadMetadata(session, worker.getWorker(), job);
    var started = libx264Started(job.getJobAttemptId());

    try (var sending =
        BoundedTask.start(() -> registry.placement.dispatch(job, Optional.empty()))) {
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
      var report =
          new FutureTask<Void>(
              () -> registry.reports.checkReportedEncoderBackend(WORKER_ID, session, started),
              null);
      var admission = new FutureTask<>(() -> registry.uploads.authorizesUpload(WORKER_ID, upload));
      try {
        LiveWorkerConnectionRegistryFixture.startBlocked(report);
        LiveWorkerConnectionRegistryFixture.startBlocked(admission);
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5))).isPresent();
      report.get(5, TimeUnit.SECONDS);
      assertThat(admission.get(5, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(
            registry.uploads.publishIfAuthorized(
                WORKER_ID, upload, () -> SegmentPublication.PUBLISHED))
        .contains(SegmentPublication.PUBLISHED);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should send a waiting stop only when the matching start succeeds")
  void shouldSendAWaitingStopOnlyWhenTheMatchingStartSucceeds(boolean reject) throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new GatedDispatchObserver();
    observer.reject = reject;
    var session = registry.connections.register(WORKER_ID, registration(), observer);
    var target = new ExecutionTargetId(session.toString());
    var job = variantJob();
    var stream = fromProto(job.getStreamSessionId());
    var id = fromProto(job.getJobAttemptId());
    var stop = new FutureTask<>(() -> registry.control.stopVariant(stream, "720p", id));

    try (var sending =
        BoundedTask.start(() -> registry.placement.dispatchTo(target, job, Optional.empty()))) {
      try {
        assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
        LiveWorkerConnectionRegistryFixture.startBlocked(stop);
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(Duration.ofSeconds(5)).isPresent()).isEqualTo(!reject);
      assertThat(stop.get(5, TimeUnit.SECONDS)).isEqualTo(!reject);
    }

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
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
    var registry = variant.registry();
    var stream = variant.sessionId();
    var stale = UUID.randomUUID();
    try (var wake = variant.wake()) {
      variant.publish(
          () -> {
            var stop = new FutureTask<>(() -> registry.control.stopVariant(stream, "720p", stale));
            Thread.startVirtualThread(stop);
            await().atMost(3, TimeUnit.SECONDS).until(stop::isDone);
            assertThat(stop.resultNow()).isFalse();
            return SegmentPublication.PUBLISHED;
          });
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(variant.isRunning()).isTrue();
    }
  }

  @Test
  @DisplayName("Should expose the connection when acknowledgement is in progress")
  void shouldExposeConnectionWhenAcknowledgementIsInProgress() throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new BlockingAcceptanceObserver();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var registration =
          executor.submit(() -> registry.connections.register(WORKER_ID, registration(), observer));
      try {
        assertThat(observer.acceptanceReached.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(registry.placement.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
      } finally {
        observer.acceptanceRelease.countDown();
      }
      registration.get(5, TimeUnit.SECONDS);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should send a waiting hold command only when acceptance succeeds")
  void shouldSendWaitingHoldCommandOnlyWhenAcceptanceSucceeds(boolean reject) throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new BlockingAcceptanceObserver();
    observer.reject = reject;

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var registration =
          executor.submit(() -> registry.connections.register(WORKER_ID, registration(), observer));
      FutureTask<Void> hold;
      try {
        assertThat(observer.acceptanceReached.await(5, TimeUnit.SECONDS)).isTrue();
        var target =
            registry
                .placement
                .eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty())
                .iterator()
                .next();
        hold = new FutureTask<>(() -> registry.control.holdBack(target, Map.of()), null);
        LiveWorkerConnectionRegistryFixture.startBlocked(hold);
      } finally {
        observer.acceptanceRelease.countDown();
      }

      hold.get(5, TimeUnit.SECONDS);
      if (reject) {
        assertThatThrownBy(() -> registration.get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(observer.sent).isEmpty();
        return;
      }

      registration.get(5, TimeUnit.SECONDS);
      assertThat(observer.sent)
          .extracting(EstablishWorkerSessionResponse::getCommandCase)
          .containsExactly(
              EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
              EstablishWorkerSessionResponse.CommandCase.HOLD_BACK);
    }
  }

  @Test
  @DisplayName("Should remove the connection when its initial acknowledgement fails")
  void shouldRemoveConnectionWhenInitialAcknowledgementFails() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var workerRegistration = registration();
    var observer = new RejectingAcceptanceObserver();

    assertThatThrownBy(() -> registry.connections.register(WORKER_ID, workerRegistration, observer))
        .isInstanceOf(RuntimeException.class);

    assertThat(registry.placement.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
    assertThat(registry.placement.dispatch(variantJob(), Optional.empty())).isEmpty();
  }

  @Test
  @DisplayName("Should restore the previous connection when replacement acknowledgement fails")
  void shouldRestorePreviousConnectionWhenReplacementAcknowledgementFails() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var originalResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(WORKER_ID, registration(), collecting(originalResponses));
    var workerRegistration = registration();
    var observer = new RejectingAcceptanceObserver();

    assertThatThrownBy(() -> registry.connections.register(WORKER_ID, workerRegistration, observer))
        .isInstanceOf(RuntimeException.class);

    assertThat(registry.placement.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(registry.placement.dispatch(variantJob(), Optional.empty())).isPresent();
    assertThat(originalResponses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
  }

  @Test
  @DisplayName("Should keep both attempts of one variant when a replacement registration fails")
  void shouldKeepBothAttemptsOfOneVariantWhenAReplacementRegistrationFails() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var worker = registration(UUID.randomUUID(), 2);
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var session = registry.connections.register(WORKER_ID, worker, collecting(responses));
    var first = variantJob();
    var second = first.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var stream = fromProto(first.getStreamSessionId());
    var firstId = fromProto(first.getJobAttemptId());
    assertThat(registry.placement.dispatch(first, Optional.empty())).isPresent();
    assertThat(registry.placement.dispatch(second, Optional.empty())).isPresent();

    var replacement = registration();
    var observer = new RejectingAcceptanceObserver();
    assertThatThrownBy(() -> registry.connections.register(WORKER_ID, replacement, observer))
        .isInstanceOf(StatusRuntimeException.class);

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    assertThat(registry.control.stopVariant(stream, "720p", firstId)).isTrue();
    assertThat(responses.getLast().getStopVariant().getJobAttemptId())
        .isEqualTo(first.getJobAttemptId());
    assertThat(registry.reports.endReportedJobAttempt(WORKER_ID, session, firstId))
        .isInstanceOf(ReportedJobAttemptEnd.StoppedByServer.class);
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    var upload = uploadMetadata(session, worker.getWorker(), second);
    assertThat(registry.uploads.authorizesUpload(WORKER_ID, upload)).isTrue();
    assertThat(
            registry.uploads.authorizesUpload(fromProto(worker.getWorker().getWorkerId()), upload))
        .isFalse();
    registry.control.stopStreamSession(stream);
    assertThat(registry.uploads.authorizesUpload(WORKER_ID, upload)).isFalse();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should accept a replacement worker before dispatching work to it when managing a connection")
  void shouldAcceptReplacementWorkerBeforeDispatchingWorkToItWhenManagingConnection()
      throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var replacementClosing = new CountDownLatch(1);
    var continueReplacement = new CountDownLatch(1);
    var original = new BlockingCloseObserver(replacementClosing, continueReplacement);
    registry.connections.register(WORKER_ID, registration(), original);
    var replacementResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var replacement =
          executor.submit(
              () ->
                  registry.connections.register(
                      WORKER_ID, registration(), collecting(replacementResponses)));
      assertThat(replacementClosing.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(replacement).isNotDone();

      assertThat(registry.placement.dispatch(variantJob(), Optional.empty())).isPresent();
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
    var held = new HeldSegmentRequests(new SimpleMeterRegistry());
    var registry = LiveWorkerConnectionRegistryFixture.registryWaking(held);
    var observer = new GatedDispatchObserver();
    var session = registry.connections.register(WORKER_ID, registration(), observer);
    var old = new ExecutionTargetId(session.toString());
    var job = variantJob();
    var successor = variantJob();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor();
        var wake = held.nextWake(fromProto(job.getStreamSessionId()), "720p")) {
      var pending =
          executor.submit(() -> registry.placement.dispatchTo(old, job, Optional.empty()));
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
      var reconnect =
          executor.submit(
              () ->
                  registry.connections.register(WORKER_ID, registration(), collecting(responses)));
      try {
        await().atMost(3, TimeUnit.SECONDS).until(() -> !responses.isEmpty());
        var accepted = responses.getFirst().getSessionAccepted();
        var target = new ExecutionTargetId(fromProto(accepted.getWorkerSessionId()).toString());
        assertThat(registry.placement.dispatchTo(target, successor, Optional.empty())).isPresent();
        assertThat(responses.getLast().getStartVariant().getJob()).isEqualTo(successor);
        assertThat(pending).isNotDone();
        assertThat(wake.await(Duration.ZERO)).isFalse();
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(pending.get(5, TimeUnit.SECONDS)).isEmpty();
      reconnect.get(5, TimeUnit.SECONDS);
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(registry.control.isRunning(fromProto(successor.getStreamSessionId()), "720p"))
          .isTrue();
      assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    }
  }

  @Test
  @DisplayName("Should report dispatch failure when a disconnect completes mid-dispatch")
  void shouldReportDispatchFailureWhenDisconnectCompletesMidDispatch() throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new GatedDispatchObserver();
    var workerSessionId = registry.connections.register(WORKER_ID, registration(), observer);
    var job = variantJob();
    var streamSessionId = fromProto(job.getStreamSessionId());

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatching = executor.submit(() -> registry.placement.dispatch(job, Optional.empty()));
      // The dispatcher is inside tryDispatch, mid-send, before its active-attempt put.
      assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();

      registry.connections.disconnect(WORKER_ID, workerSessionId);
      observer.dispatchRelease.countDown();

      assertThat(dispatching.get(5, TimeUnit.SECONDS)).isEmpty();
      assertThat(registry.control.isRunning(streamSessionId, job.getVariant().getVariantLabel()))
          .isFalse();
    }
  }

  @Test
  @DisplayName("Should roll back the old encode when a worker reconnects during send")
  void shouldRollBackTheOldEncodeWhenAWorkerReconnectsDuringSend() throws Exception {
    var held = new HeldSegmentRequests(new SimpleMeterRegistry());
    var registry = LiveWorkerConnectionRegistryFixture.registryWaking(held);
    var observer = new GatedDispatchObserver();
    var worker = registration(WORKER_ID, libx264Encoder());
    var oldSession = registry.connections.register(WORKER_ID, worker, observer);
    var job = encodeJob("h264");
    var stream = fromProto(job.getStreamSessionId());
    var variant = job.getVariant().getVariantLabel();
    var bound = Duration.ofSeconds(5);

    try (var wake = held.nextWake(stream, variant);
        var sending = BoundedTask.start(() -> registry.placement.dispatch(job, Optional.empty()))) {
      try {
        assertThat(observer.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();
        BoundedTask.runWithin(bound, () -> registry.connections.disconnect(WORKER_ID, oldSession));
        registry.connections.register(WORKER_ID, worker, new CancellableObserver());
        assertThat(wake.await(Duration.ZERO)).isFalse();
      } finally {
        observer.dispatchRelease.countDown();
      }

      assertThat(sending.await(bound)).isEmpty();
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(registry.control.isRunning(stream, variant)).isFalse();
      assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    }

    var replacement = job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(registry.placement.dispatch(replacement, Optional.empty())).isPresent();
    try (var wake = held.nextWake(stream, variant)) {
      assertThat(
              registry.reports.endReportedJobAttempt(
                  WORKER_ID, oldSession, fromProto(job.getJobAttemptId())))
          .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
      assertThat(wake.await(Duration.ZERO)).isFalse();
      assertThat(registry.control.isRunning(stream, variant)).isTrue();
      assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    }
  }

  @Test
  @DisplayName(
      "Should report dispatch failure when the worker call is cancelled but not yet reaped")
  void shouldReportDispatchFailureWhenWorkerCallIsCancelledButNotYetReaped() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new CancellableObserver();
    registry.connections.register(WORKER_ID, registration(), observer);
    observer.cancel();
    var job = variantJob();

    var dispatched = registry.placement.dispatch(job, Optional.empty());

    assertThat(dispatched).isEmpty();
    assertThat(
            registry.control.isRunning(
                fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel()))
        .isFalse();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should report health and capacity only for the requested source namespace when managing a connection")
  void shouldReportHealthAndCapacityOnlyForRequestedSourceNamespaceWhenManagingConnection() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(WORKER_ID, registration(), new CancellableObserver());
    var unavailableNamespace = UUID.randomUUID();

    assertThat(registry.placement.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(registry.placement.hasConnectedWorker(unavailableNamespace)).isFalse();
    assertThat(registry.placement.availableSlots(unavailableNamespace)).isZero();
    assertThat(
            registry.placement.eligibleWorkers(
                unavailableNamespace, streamCopyDecision(), Optional.empty()))
        .isEmpty();
    assertThat(registry.placement.videoCopySupportByWorker(SOURCE_NAMESPACE_ID)).hasSize(1);
    assertThat(registry.placement.videoCopySupportByWorker(unavailableNamespace)).isEmpty();
  }

  @Test
  @DisplayName("Should total available capacity across distinct workers when managing a connection")
  void shouldTotalAvailableCapacityAcrossDistinctWorkersWhenManagingConnection() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var secondWorkerId = UUID.randomUUID();
    registry.connections.register(WORKER_ID, registration(WORKER_ID, 1), new CancellableObserver());
    registry.connections.register(
        secondWorkerId, registration(secondWorkerId, 2), new CancellableObserver());

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(3);
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .hasSize(2);

    assertThat(registry.placement.dispatch(variantJob(), Optional.empty())).isPresent();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(2);
  }

  @ParameterizedTest(name = "{2} encode")
  @CsvSource({"VIDEO_CODEC_FAMILY_AV1, libsvtav1, av1", "VIDEO_CODEC_FAMILY_HEVC, libx265, hevc"})
  @DisplayName(
      "Should dispatch an encode only to a worker that advertises an encoder for its codec family")
  void shouldDispatchAnEncodeOnlyToAWorkerThatAdvertisesAnEncoderForItsCodecFamily(
      VideoCodecFamily family, String encoder, String codecFamilyName) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var h264OnlyResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var familyResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var familyWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        collecting(h264OnlyResponses));
    var job = encodeJob(codecFamilyName);

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        familyWorkerId,
        registration(familyWorkerId, softwareEncoder(family, encoder)),
        collecting(familyResponses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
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
  @DisplayName("Should dispatch a stream copy to a worker that advertises no encoder")
  void shouldDispatchAStreamCopyToAWorkerThatAdvertisesNoEncoder() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(WORKER_ID, registration(), new CancellableObserver());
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

    assertThat(registry.placement.dispatch(copyJob, Optional.empty())).isPresent();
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
      "Should dispatch a job that names a layout of 3, 4, 7 or 8 channels only to a worker that"
          + " lists probe version 7")
  void shouldDispatchAJobThatNamesALayoutOf3478ChannelsOnlyToAWorkerThatListsProbeVersion7(
      AudioChannelLayout layout) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var version6Responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var version7Responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var version7WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID, registrationListingProbeVersion(WORKER_ID, 6), collecting(version6Responses));
    var job = audioEncodeJob(layout);

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        version7WorkerId,
        registrationListingProbeVersion(version7WorkerId, 7),
        collecting(version7Responses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    assertThat(version6Responses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(version7Responses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob())
        .isEqualTo(job);
  }

  @Test
  @DisplayName(
      "Should dispatch and count a job that names a quad layout on a worker that lists only a later"
          + " probe version")
  void shouldDispatchAndCountAJobThatNamesAQuadLayoutOnAWorkerThatListsOnlyALaterProbeVersion() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registrationListingProbeVersion(WORKER_ID, 8), new CancellableObserver());
    var job = audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD);

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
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
      "Should dispatch a job that names no layout or one of 1, 2, 5 or 6 channels to a worker"
          + " without probe version 7")
  void shouldDispatchAJobThatNamesNoLayoutOrOneOf1256ChannelsToAWorkerWithoutProbeVersion7(
      AudioChannelLayout layout) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registrationListingProbeVersion(WORKER_ID, 6), new CancellableObserver());

    assertThat(registry.placement.dispatch(audioEncodeJob(layout), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should count free slots and offer execution targets only on probe version 7 workers when a"
          + " job names a quad layout")
  void shouldCountFreeSlotsAndOfferTargetsOnlyOnProbeVersion7WorkersWhenAJobNamesAQuadLayout() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var version7WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID, registrationListingProbeVersion(WORKER_ID, 6), new CancellableObserver());
    var quad = audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD).getDecision();
    var stereo = audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO).getDecision();

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, quad, Optional.empty()))
        .isZero();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, quad, Optional.empty()))
        .isEmpty();

    registry.connections.register(
        version7WorkerId,
        registrationListingProbeVersion(version7WorkerId, 7),
        new CancellableObserver());

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, quad, Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, stereo, Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, quad, Optional.empty()))
        .singleElement()
        .isIn(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, stereo, Optional.empty()));
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, stereo, Optional.empty()))
        .hasSize(2);
  }

  // A worker that knows no audio renditions reads a job with renditions as a job without an audio
  // mode and refuses it (#1025).
  @Test
  @DisplayName(
      "Should dispatch, count and offer a job with audio renditions on the worker that lists them"
          + " when a worker without them is also connected")
  void shouldDispatchCountAndOfferARenditionsJobOnTheListingWorkerWhenAnOlderWorkerIsConnected() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    var otherResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        WORKER_ID, registrationListingProbeVersion(WORKER_ID, 7), collecting(otherResponses));
    var job = renditionsJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isZero();
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEmpty();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        listingWorkerId,
        registrationListingAudioRenditions(listingWorkerId, 7),
        collecting(listingResponses));

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var version7WorkerId = UUID.randomUUID();
    var version7Responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        WORKER_ID, registrationListingAudioRenditions(WORKER_ID, 6), new CancellableObserver());
    var job = renditionsJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE);

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        version7WorkerId,
        registrationListingAudioRenditions(version7WorkerId, 7),
        collecting(version7Responses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    assertThat(version7Responses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  // A session delivers audio renditions when a connected worker of its source, busy or not, lists
  // them (ADR 0043).
  @Test
  @DisplayName(
      "Should report that a worker delivers audio renditions for its own source namespace alone"
          + " when a connected worker that lists them has no free slot")
  void shouldReportRenditionsDeliveredForItsOwnSourceAloneWhenAListingWorkerHasNoFreeSlot() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID, registrationListingProbeVersion(WORKER_ID, 7), new CancellableObserver());

    assertThat(registry.placement.deliversAudioRenditions(SOURCE_NAMESPACE_ID)).isFalse();

    registry.connections.register(
        listingWorkerId,
        registrationListingAudioRenditions(listingWorkerId, 7).toBuilder()
            .setAvailableSlots(0)
            .build(),
        new CancellableObserver());

    assertThat(registry.placement.deliversAudioRenditions(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(registry.placement.deliversAudioRenditions(UUID.randomUUID())).isFalse();
  }

  // A worker that predates a rewrite ignores the field and would deliver the copy unchanged, so
  // the server sends the job only to a worker that lists the rewrite (ADR 0036).
  @ParameterizedTest
  @EnumSource(
      value = BitstreamRewrite.class,
      names = {"BITSTREAM_REWRITE_UNSPECIFIED", "UNRECOGNIZED"},
      mode = EnumSource.Mode.EXCLUDE)
  @DisplayName(
      "Should dispatch a copy that lists a rewrite only to a worker that lists the rewrite")
  void shouldDispatchACopyThatListsARewriteOnlyToAWorkerThatListsTheRewrite(
      BitstreamRewrite rewrite) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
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
    registry.connections.register(
        WORKER_ID,
        registrationSupporting(WORKER_ID, otherRewrites),
        collecting(otherRewritesResponses));
    var job = copyJob(pqCopy().addBitstreamRewrites(rewrite));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        listingWorkerId,
        registrationSupporting(
            listingWorkerId, plannedOutputSupport().addBitstreamRewrites(rewrite)),
        collecting(listingResponses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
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
      "Should dispatch a copy that carries a planned output only to a worker that lists the planned"
          + " output")
  void shouldDispatchACopyThatCarriesAPlannedOutputOnlyToAWorkerThatListsThePlannedOutput(
      String plannedOutput, VideoDecision.Builder video) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var everyRewrite =
        WorkerCapabilities.newBuilder()
            .addAllBitstreamRewrites(
                EnumSet.complementOf(
                    EnumSet.of(
                        BitstreamRewrite.BITSTREAM_REWRITE_UNSPECIFIED,
                        BitstreamRewrite.UNRECOGNIZED)));
    registry.connections.register(
        WORKER_ID, registrationSupporting(WORKER_ID, everyRewrite), new CancellableObserver());
    var job = copyJob(video);

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        listingWorkerId,
        registrationSupporting(listingWorkerId, plannedOutputSupport()),
        collecting(listingResponses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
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
      "Should dispatch a Dolby Vision copy in a dvh1 or dav1 sample entry only to a worker that"
          + " lists that sample entry")
  void shouldDispatchADolbyVisionCopyInADvh1OrDav1SampleEntryOnlyToAWorkerThatListsIt(
      DolbyVisionSampleEntry sampleEntry, VideoCopyFeature needed, VideoCopyFeature other) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        WORKER_ID,
        registrationSupporting(WORKER_ID, plannedOutputSupport().addVideoCopyFeatures(other)),
        new CancellableObserver());
    var job = copyJob(pqCopy().setDolbyVisionOutput(dolbyVisionOutput(sampleEntry)));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        listingWorkerId,
        registrationSupporting(
            listingWorkerId, plannedOutputSupport().addVideoCopyFeatures(needed)),
        collecting(listingResponses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    assertThat(listingResponses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @ParameterizedTest
  @EnumSource(
      value = DolbyVisionSampleEntry.class,
      names = {"DOLBY_VISION_SAMPLE_ENTRY_HVC1", "DOLBY_VISION_SAMPLE_ENTRY_AV01"})
  @DisplayName(
      "Should dispatch a Dolby Vision copy in an hvc1 or av01 sample entry to a worker that lists"
          + " only the planned output")
  void
      shouldDispatchADolbyVisionCopyInAnHvc1OrAv01SampleEntryToAWorkerThatListsOnlyThePlannedOutput(
          DolbyVisionSampleEntry sampleEntry) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID,
        registrationSupporting(WORKER_ID, plannedOutputSupport()),
        new CancellableObserver());

    assertThat(
            registry.placement.dispatch(
                copyJob(pqCopy().setDolbyVisionOutput(dolbyVisionOutput(sampleEntry))),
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID,
        registrationSupporting(
            WORKER_ID, plannedOutputSupport().addAllVideoCopyFeaturesValue(featureValues)),
        new CancellableObserver());

    assertThat(registry.placement.videoCopySupportByWorker(SOURCE_NAMESPACE_ID))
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
      "Should dispatch an encode with its planned range to a worker that lists no copy feature")
  void shouldDispatchAnEncodeWithItsPlannedRangeToAWorkerThatListsNoCopyFeature() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());
    var encode = encodeJob("h264").toBuilder();
    encode.getDecisionBuilder().getVideoBuilder().setOutputDynamicRange(sdrRange());

    assertThat(registry.placement.dispatch(encode.build(), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should count free slots and offer execution targets only on workers that list a copy's"
          + " rewrite")
  void shouldCountFreeSlotsAndOfferTargetsOnlyOnWorkersThatListACopysRewrite() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registrationSupporting(WORKER_ID, plannedOutputSupport()),
        new CancellableObserver());
    var stripping =
        copyJob(
                pqCopy()
                    .addBitstreamRewrites(BitstreamRewrite.BITSTREAM_REWRITE_STRIP_DOLBY_VISION))
            .getDecision();

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .isZero();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .isEmpty();

    var listingSessionId =
        registry.connections.register(
            listingWorkerId,
            registrationSupporting(
                listingWorkerId,
                plannedOutputSupport()
                    .addBitstreamRewrites(BitstreamRewrite.BITSTREAM_REWRITE_STRIP_DOLBY_VISION)),
            new CancellableObserver());

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, stripping, Optional.empty()))
        .containsExactly(new ExecutionTargetId(listingSessionId.toString()));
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    var listingResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var everyOtherFeature = EnumSet.complementOf(EnumSet.copyOf(needed));
    everyOtherFeature.removeAll(
        EnumSet.of(
            VideoEncodeFeature.VIDEO_ENCODE_FEATURE_UNSPECIFIED, VideoEncodeFeature.UNRECOGNIZED));
    var partialFeatures = new ArrayList<>(everyOtherFeature);
    partialFeatures.addAll(needed.subList(1, needed.size()));
    registry.connections.register(
        WORKER_ID,
        registration(WORKER_ID, svtAv1Encoder(partialFeatures), libx264Encoder()),
        new CancellableObserver());
    var job = encodeJob(video);

    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();

    registry.connections.register(
        listingWorkerId,
        registration(listingWorkerId, svtAv1Encoder(needed)),
        collecting(listingResponses));

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    assertThat(listingResponses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .extracting(response -> response.getStartVariant().getJob())
        .containsExactly(softwareEncoderAskedFor(job));
  }

  static Stream<Arguments> encodesBeyond8BitSdr() {
    var standard =
        Av1EncodeCase.encodes()
            .filter(encode -> !encode.features().isEmpty())
            .map(
                encode ->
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, svtAv1Encoder(List.of())), collecting(responses));
    var job = encodeJob(video);

    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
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
      "Should count free slots and offer execution targets only on workers whose encoder lists an"
          + " HDR encode's feature")
  void shouldCountFreeSlotsAndOfferTargetsOnlyOnWorkersWhoseEncoderListsAnHdrEncodesFeature() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var listingWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT))),
        new CancellableObserver());
    var hdr10 =
        encodeJob(av1Encode(rangeOf(CompatibleBase.COMPATIBLE_BASE_PQ)).setOutputBitDepth(10))
            .getDecision();

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, hdr10, Optional.empty()))
        .isZero();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, hdr10, Optional.empty()))
        .isEmpty();

    var listingSessionId =
        registry.connections.register(
            listingWorkerId,
            registration(
                listingWorkerId,
                svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ))),
            new CancellableObserver());

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, hdr10, Optional.empty()))
        .isOne();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, hdr10, Optional.empty()))
        .containsExactly(new ExecutionTargetId(listingSessionId.toString()));
  }

  // The decision plans an encode only in a codec family whose encoder a worker with a free slot
  // runs, so a busy worker's encode features must not plan an encode that only it writes. The
  // refusal of an encode that no free worker runs still counts busy workers' encoders.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @Test
  @DisplayName(
      "Should list only the encoders of workers with a free slot as encodable, and every connected"
          + " worker's encoders as verified")
  void shouldListOnlyTheEncodersOfWorkersWithAFreeSlotAsEncodableAndEveryWorkersAsVerified() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var idleWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(WORKER_ID, svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ))),
        new CancellableObserver());
    assertThat(registry.placement.dispatch(encodeJob(av1Encode(sdrRange())), Optional.empty()))
        .isPresent();
    registry.connections.register(
        idleWorkerId,
        registration(
            idleWorkerId,
            svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT)).toBuilder()
                .addEncodeFeaturesValue(99)
                .build()),
        new CancellableObserver());

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).advertised())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, VERIFIED).advertised())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactlyInAnyOrder(
            Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.PQ),
            Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
  }

  @Test
  @DisplayName("Should preserve earlier offers without reserving a slot when the last slot fills")
  void shouldPreserveEarlierOffersWithoutReservingASlotWhenTheLastSlotFills() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID,
        withSoftwareEncoder(registration(WORKER_ID, av1Nvenc()), svtAv1Encoder(List.of())),
        new CancellableObserver());

    var before = registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);
    assertThat(registry.placement.dispatch(encodeJob("av1"), Optional.empty())).isPresent();
    var busy = registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);

    assertThat(before.hardwareCodecFamilies()).containsExactly("av1");
    assertThat(before.software()).hasSize(1);
    assertThat(busy.advertised()).isEmpty();
    assertThat(busy.software()).isEmpty();
    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, VERIFIED)).isEqualTo(before);
  }

  // A software encode after a hardware encoder failure runs on the software encoder, so its plan
  // reads the software encoders apart from the hardware encoders of the same codec family
  // (ADR 0044).
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @Test
  @DisplayName(
      "Should list the software encoders apart from the hardware encoders, the encodable ones only"
          + " from workers with a free slot")
  void shouldListTheSoftwareEncodersApartFromTheHardwareEncoders() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var idleWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        withSoftwareEncoder(
            registration(WORKER_ID, av1Nvenc()),
            svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ))),
        new CancellableObserver());
    assertThat(registry.placement.dispatch(encodeJob(av1Encode(sdrRange())), Optional.empty()))
        .isPresent();
    registry.connections.register(
        idleWorkerId,
        withSoftwareEncoder(
            registration(idleWorkerId, av1Nvenc()),
            svtAv1Encoder(List.of(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT))),
        new CancellableObserver());

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).software())
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(Set.of(com.streamarr.server.domain.streaming.VideoEncodeFeature.TEN_BIT));
    var verified = registry.placement.encoders(SOURCE_NAMESPACE_ID, VERIFIED);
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var sessionId =
        registry.connections.register(
            WORKER_ID,
            registration(
                WORKER_ID,
                svtAv1Encoder(
                    List.of(
                        VIDEO_ENCODE_FEATURE_TEN_BIT,
                        VIDEO_ENCODE_FEATURE_HLG,
                        VIDEO_ENCODE_FEATURE_PQ,
                        VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ))),
            new CancellableObserver());
    var pinned = WorkerVerifiedEncoderFixture.libsvtav1();
    var job = encodeJob(videoFor(encode));

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isOne();
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .containsExactly(new ExecutionTargetId(sessionId.toString()));
    assertThat(registry.placement.dispatch(job, Optional.of(pinned))).isPresent();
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var remaining = encode.features().stream().filter(feature -> feature != missing).toList();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, svtAv1Encoder(remaining)), new CancellableObserver());
    var pinned =
        RemoteEncoderBackendMapper.workerVerifiedEncoder(svtAv1Encoder(encode.features()))
            .orElseThrow();
    var job = encodeJob(videoFor(encode));

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isZero();
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isEmpty();
    assertThat(registry.placement.dispatch(job, Optional.of(pinned))).isEmpty();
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var version7WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID, libx264RegistrationListingProbeVersion(WORKER_ID, 6), new CancellableObserver());
    var version7WorkerSessionId =
        registry.connections.register(
            version7WorkerId,
            libx264RegistrationListingProbeVersion(version7WorkerId, 7),
            new CancellableObserver());
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var quad = h264EncodeNaming(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD);
    var stereo = h264EncodeNaming(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, quad, Optional.of(pinned)))
        .isOne();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, quad, Optional.of(pinned)))
        .containsExactly(new ExecutionTargetId(version7WorkerSessionId.toString()));
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, stereo, Optional.of(pinned)))
        .isEqualTo(2);
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, stereo, Optional.of(pinned)))
        .hasSize(2);
  }

  @Test
  @DisplayName(
      "Should count only software and keyframe-verified encoders when reporting the codec families that workers encode")
  void shouldCountOnlySoftwareAndKeyframeVerifiedEncodersWhenReportingEncodableCodecFamilies() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var otherWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID,
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"),
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc")),
        new CancellableObserver());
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

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .isEmpty();

    registry.connections.register(otherWorkerId, otherWorker.build(), new CancellableObserver());

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .containsExactlyInAnyOrder("hevc", "av1");
    assertThat(registry.placement.encoders(unreachableNamespace, FREE_NOW).codecFamilies())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should count an encode's free slots only on workers that encode its codec family and give a copy unbounded slots on every worker")
  void shouldCountAnEncodesFreeSlotsOnlyOnWorkersThatEncodeItsCodecFamily() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var av1WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        new CancellableObserver());
    registry.connections.register(
        av1WorkerId,
        registration(
            av1WorkerId, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")),
        new CancellableObserver());
    var hevcCopy =
        encodeJob("hevc").getDecision().toBuilder()
            .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
            .setVideo(
                VideoDecision.newBuilder()
                    .setMode(VideoMode.VIDEO_MODE_COPY)
                    .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC))
            .build();

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("av1").getDecision(), Optional.empty()))
        .isOne();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("hevc").getDecision(), Optional.empty()))
        .isZero();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, hevcCopy, Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
  }

  @Test
  @DisplayName(
      "Should dispatch two copies and an encode and refuse a second encode when the worker has one slot")
  void shouldDispatchTwoCopiesAndAnEncodeAndRefuseASecondEncodeWhenTheWorkerHasOneSlot() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());

    // The encode dispatches beside a copy, and the second copy while the encode holds the slot.
    assertThat(registry.placement.dispatch(remuxJob(), Optional.empty())).isPresent();
    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isPresent();
    assertThat(
            registry.placement.dispatch(
                audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO), Optional.empty()))
        .isPresent();

    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave a copy's slots unbounded and its execution targets in place when every slot holds an encode")
  void shouldLeaveACopysSlotsUnboundedAndItsTargetsInPlaceWhenEverySlotHoldsAnEncode() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());

    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isPresent();

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.empty()))
        .isZero();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .isEqualTo(TranscodeExecutor.UNBOUNDED_SLOTS);
    assertThat(
            registry.placement.availableSlots(
                UUID.randomUUID(), streamCopyDecision(), Optional.empty()))
        .isZero();
  }

  @Test
  @DisplayName(
      "Should offer an encode only the workers that encode its codec family as execution targets")
  void shouldOfferAnEncodeOnlyTheWorkersThatEncodeItsCodecFamilyAsExecutionTargets() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var av1WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        new CancellableObserver());
    registry.connections.register(
        av1WorkerId,
        registration(
            av1WorkerId, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")),
        new CancellableObserver());
    var allWorkers =
        registry.placement.eligibleWorkers(
            SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty());

    var av1Targets =
        registry.placement.eligibleWorkers(
            SOURCE_NAMESPACE_ID, encodeJob("av1").getDecision(), Optional.empty());

    assertThat(allWorkers).hasSize(2);
    assertThat(av1Targets).singleElement().isIn(allWorkers);
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.empty()))
        .singleElement()
        .isIn(allWorkers)
        .isNotEqualTo(av1Targets.iterator().next());
  }

  @Test
  @DisplayName("Should leave out a codec family when every worker that encodes it has no free slot")
  void shouldLeaveOutACodecFamilyWhenEveryWorkerThatEncodesItHasNoFreeSlot() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var av1WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        new CancellableObserver());
    registry.connections.register(
        av1WorkerId,
        registration(
            av1WorkerId, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")),
        new CancellableObserver());

    assertThat(registry.placement.dispatch(encodeJob("av1"), Optional.empty())).isPresent();

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .containsOnly("h264");
  }

  @Test
  @DisplayName(
      "Should report a codec family as encoded in hardware only when a worker with a free slot"
          + " counts a hardware encoder for it")
  void
      shouldReportACodecFamilyAsEncodedInHardwareOnlyWhenAWorkerWithAFreeSlotCountsAHardwareEncoderForIt() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"),
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "hevc_nvenc"),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        new CancellableObserver());

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies())
        .containsExactly("av1");
    assertThat(registry.placement.encoders(UUID.randomUUID(), FREE_NOW).hardwareCodecFamilies())
        .isEmpty();

    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isPresent();

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a codec family among the verified hardware families when the worker that counts"
          + " its hardware encoder has no free slot")
  void
      shouldKeepACodecFamilyAmongTheVerifiedHardwareFamiliesWhenTheWorkerThatCountsItsHardwareEncoderHasNoFreeSlot() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"),
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "hevc_nvenc"),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        new CancellableObserver());

    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isPresent();

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies())
        .isEmpty();
    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, VERIFIED).hardwareCodecFamilies())
        .containsExactly("av1");
    assertThat(registry.placement.encoders(UUID.randomUUID(), VERIFIED).hardwareCodecFamilies())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should start AV1 variants on the hardware AV1 worker until it has no free slot when a"
          + " software AV1 worker registered first")
  void
      shouldStartAv1VariantsOnTheHardwareAv1WorkerUntilItHasNoFreeSlotWhenASoftwareAv1WorkerRegisteredFirst() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registerSoftwareThenHardwareAv1Workers(registry);

    var first = registry.placement.dispatch(encodeJob("av1"), Optional.empty()).orElseThrow();
    var second = registry.placement.dispatch(encodeJob("av1"), Optional.empty()).orElseThrow();

    assertThat(first)
        .isInstanceOfSatisfying(
            VariantDispatch.Encode.class,
            encode -> assertThat(encode.encoder().backend().encoder()).isEqualTo("av1_nvenc"));
    assertThat(second)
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var hardwareTarget = registerSoftwareThenHardwareAv1Workers(registry);

    var targets =
        registry.placement.eligibleWorkers(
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var nvenc =
        keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc");
    var gated = new GatedDispatchObserver();
    var gatedSession =
        registry.connections.register(WORKER_ID, registration(WORKER_ID, nvenc), gated);
    var withdrawnWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    var withdrawnRegistration = registration(withdrawnWorkerId, 2).toBuilder();
    withdrawnRegistration.getCapabilitiesBuilder().addVideoEncoders(nvenc);
    var withdrawnSession =
        registry.connections.register(
            withdrawnWorkerId, withdrawnRegistration.build(), new CancellableObserver());
    var softwareWorkerId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
    registry.connections.register(
        softwareWorkerId,
        registration(softwareWorkerId, libx264Encoder()),
        new CancellableObserver());
    var running = encodeJob("h264");
    assertThat(
            registry.placement.dispatchTo(
                new ExecutionTargetId(withdrawnSession.toString()),
                running,
                Optional.of(RemoteEncoderBackendMapper.workerVerifiedEncoder(nvenc).orElseThrow())))
        .isPresent();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatching =
          executor.submit(() -> registry.placement.dispatch(encodeJob("h264"), Optional.empty()));
      assertThat(gated.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();

      registry.reports.checkReportedEncoderBackend(
          withdrawnWorkerId, withdrawnSession, libx264Started(running.getJobAttemptId()));
      registry.connections.disconnect(WORKER_ID, gatedSession);
      gated.dispatchRelease.countDown();

      assertThat(dispatching.get(5, TimeUnit.SECONDS))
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var dolbyVisionToPq = svtAv1Encoder(Av1EncodeCase.DOLBY_VISION_TO_PQ.features());
    var gated = new GatedDispatchObserver();
    var gatedSession =
        registry.connections.register(WORKER_ID, registration(WORKER_ID, dolbyVisionToPq), gated);
    var nextWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    var nextResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var nextSession =
        registry.connections.register(
            nextWorkerId, registration(nextWorkerId, dolbyVisionToPq), collecting(nextResponses));
    var pqOnly =
        VideoEncodersChanged.newBuilder()
            .addVideoEncoders(svtAv1Encoder(List.of(VIDEO_ENCODE_FEATURE_PQ)))
            .build();

    var job = encodeJob(videoFor(Av1EncodeCase.DOLBY_VISION_TO_PQ));
    var pin =
        pinned
            ? RemoteEncoderBackendMapper.workerVerifiedEncoder(dolbyVisionToPq)
            : Optional.<WorkerVerifiedEncoder>empty();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), pin))
        .contains(new ExecutionTargetId(nextSession.toString()));
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), pin))
        .isPositive();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatching = executor.submit(() -> registry.placement.dispatch(job, pin));
      assertThat(gated.dispatchReached.await(5, TimeUnit.SECONDS)).isTrue();

      assertThat(registry.placement.changeVideoEncoders(nextWorkerId, nextSession, pqOnly))
          .isTrue();
      registry.connections.disconnect(WORKER_ID, gatedSession);
      gated.dispatchRelease.countDown();

      assertThat(dispatching.get(5, TimeUnit.SECONDS)).isEmpty();
    } finally {
      gated.dispatchRelease.countDown();
    }

    assertThat(nextResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  private static ExecutionTargetId registerSoftwareThenHardwareAv1Workers(WorkerServices registry) {
    var hardwareWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")),
        new CancellableObserver());
    var hardwareSession =
        registry.connections.register(
            hardwareWorkerId,
            registration(
                    hardwareWorkerId,
                    keyframeVerifiedHardwareEncoder(
                        VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"))
                .toBuilder()
                .setAvailableSlots(1)
                .build(),
            new CancellableObserver());
    return new ExecutionTargetId(hardwareSession.toString());
  }

  @ParameterizedTest(name = "{2} encode with only {1}")
  @CsvSource({
    "VIDEO_CODEC_FAMILY_AV1, av1_nvenc, av1",
    "VIDEO_CODEC_FAMILY_HEVC, hevc_nvenc, hevc",
    "VIDEO_CODEC_FAMILY_H264, h264_nvenc, h264"
  })
  @DisplayName(
      "Should refuse an encode for a worker whose only encoder for the codec family is unverified hardware")
  void shouldRefuseAnEncodeForAWorkerWhoseOnlyEncoderForTheCodecFamilyIsUnverifiedHardware(
      VideoCodecFamily family, String encoder, String codecFamilyName) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID,
        registration(WORKER_ID, hardwareEncoder(family, encoder)),
        new CancellableObserver());

    assertThat(registry.placement.dispatch(encodeJob(codecFamilyName), Optional.empty())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should survive stopping a session whose worker call is cancelled but not yet reaped when managing a connection")
  void
      shouldSurviveStoppingSessionWhoseWorkerCallIsCancelledButNotYetReapedWhenManagingConnection() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var observer = new CancellableObserver();
    registry.connections.register(WORKER_ID, registration(), observer);
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    observer.cancel();
    var streamSessionId = fromProto(job.getStreamSessionId());

    registry.control.stopStreamSession(streamSessionId);

    assertThat(registry.control.isRunning(streamSessionId, job.getVariant().getVariantLabel()))
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should not block worker disconnect while a segment publish is in progress when managing a connection")
  void shouldNotBlockDisconnectWhileSegmentPublishInProgressWhenManagingConnection()
      throws Exception {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var worker =
        WorkerIdentity.newBuilder()
            .setWorkerId(toProto(WORKER_ID))
            .setBootId(toProto(UUID.randomUUID()))
            .build();
    var registration =
        WorkerRegistration.newBuilder()
            .setWorker(worker)
            .setCapabilities(
                WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID)))
            .setAvailableSlots(1)
            .build();
    var workerSessionId =
        registry.connections.register(
            WORKER_ID, registration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();

    var metadata = uploadMetadata(workerSessionId, worker, job);

    var inPublish = new CountDownLatch(1);
    var releasePublish = new CountDownLatch(1);
    Supplier<SegmentPublication> blockingPublish =
        () -> {
          inPublish.countDown();
          try {
            if (!releasePublish.await(5, TimeUnit.SECONDS)) {
              throw new AssertionError("Timed out waiting to release segment publication");
            }
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          }

          return SegmentPublication.PUBLISHED;
        };

    var bound = Duration.ofSeconds(2);
    try (var publishing =
        BoundedTask.start(
            () -> registry.uploads.publishIfAuthorized(WORKER_ID, metadata, blockingPublish))) {
      assertThat(inPublish.await(5, TimeUnit.SECONDS)).isTrue();
      Supplier<SegmentPublication> refused =
          () -> {
            throw new AssertionError("Published a queued upload after disconnect");
          };
      try (var queued =
          BoundedTask.start(
              () -> registry.uploads.publishIfAuthorized(WORKER_ID, metadata, refused))) {
        await().atMost(bound).until(queued::isBlockedOnAMonitor);
        BoundedTask.runWithin(
            bound, () -> registry.connections.disconnect(WORKER_ID, workerSessionId));
        releasePublish.countDown();

        assertThat(publishing.await(Duration.ofSeconds(5))).contains(SegmentPublication.PUBLISHED);
        assertThat(queued.await(bound)).isEmpty();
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
    var registry =
        WorkerServices.builder()
            .eventPublisher(new CapturingEventPublisher())
            .configuration(WorkerSessionServerConfiguration.builder().build())
            .meterRegistry(meterRegistry)
            .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
            .build();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var workerRegistration = registration();
    var workerSessionId =
        registry.connections.register(WORKER_ID, workerRegistration, collecting(responses));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();

    // The disconnect drains the attempt while the refused upload holds the connection monitor.
    var outcome =
        registry.uploads.publishIfAuthorized(
            WORKER_ID,
            uploadMetadata(workerSessionId, workerRegistration.getWorker(), job),
            () -> {
              registry.connections.disconnect(WORKER_ID, workerSessionId);
              return SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS;
            });

    assertThat(outcome).contains(SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS);
    assertThat(InitializationSegmentMismatchMetric.count(meterRegistry)).isEqualTo(1);
    assertThat(responses)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
    assertThat(registry.placement.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
  }

  @Test
  @DisplayName(
      "Should count each yield-to-seek and hold-back command when it reaches a connected worker's"
          + " stream")
  void shouldCountEachYieldToSeekAndHoldBackCommandWhenItReachesAConnectedWorkersStream() {
    var meterRegistry = new SimpleMeterRegistry();
    var registry = registryMetering(meterRegistry);
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(WORKER_ID, registration(), collecting(responses));
    var target = runningTargetOf(registry);

    registry.control.yieldToSeek(target, Set.of(UUID.randomUUID()), Duration.ofSeconds(3));
    registry.control.yieldToSeek(target, Set.of(), Duration.ofSeconds(3));
    registry.control.holdBack(target, Map.of(UUID.randomUUID(), Duration.ofSeconds(30)));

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
    var registry = registryMetering(new SimpleMeterRegistry());
    var registration = registration();
    registry.connections.register(WORKER_ID, registration, collecting(responses));
    var target = runningTargetOf(registry);
    var jobAttemptId = UUID.randomUUID();
    var otherJobAttemptId = UUID.randomUUID();

    registry.control.yieldToSeek(
        target, Set.of(jobAttemptId, otherJobAttemptId), Duration.ofMillis(3_500));
    registry.control.yieldToSeek(target, Set.of(), Duration.ofMillis(3_500));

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
    var registry = registryMetering(new SimpleMeterRegistry());
    var registration = registration();
    registry.connections.register(WORKER_ID, registration, collecting(responses));
    var target = runningTargetOf(registry);
    var jobAttemptId = UUID.randomUUID();
    var otherJobAttemptId = UUID.randomUUID();

    registry.control.holdBack(
        target,
        Map.of(jobAttemptId, Duration.ofMillis(30_250), otherJobAttemptId, Duration.ofSeconds(12)));
    registry.control.holdBack(target, Map.of());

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
    var registry = registryMetering(new SimpleMeterRegistry());
    registry.connections.register(WORKER_ID, registration(), collecting(responses));
    var target = runningTargetOf(registry);

    registry.control.yieldToSeek(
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
    var registry = registryMetering(new SimpleMeterRegistry());
    registry.connections.register(WORKER_ID, registration(), collecting(responses));
    var target = runningTargetOf(registry);
    var heldLonger = UUID.randomUUID();
    var heldBriefly = UUID.randomUUID();

    registry.control.holdBack(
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
    var registry = registryMetering(meterRegistry);
    var observer = new CancellableObserver();
    registry.connections.register(WORKER_ID, registration(), observer);
    var target = runningTargetOf(registry);
    observer.cancel();

    registry.control.yieldToSeek(target, Set.of(UUID.randomUUID()), Duration.ofSeconds(3));
    registry.control.holdBack(target, Map.of(UUID.randomUUID(), Duration.ofSeconds(30)));
    registry.control.yieldToSeek(
        new ExecutionTargetId("no-such-worker"), Set.of(UUID.randomUUID()), Duration.ofSeconds(3));

    assertThat(meterRegistry.counter("streamarr.streaming.seek_yield_commands").count()).isZero();
    assertThat(meterRegistry.counter("streamarr.streaming.hold_back_commands").count()).isZero();
  }

  private static WorkerServices registryMetering(SimpleMeterRegistry meterRegistry) {
    return WorkerServices.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(WorkerSessionServerConfiguration.builder().build())
        .meterRegistry(meterRegistry)
        .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
        .build();
  }

  private static ExecutionTargetId runningTargetOf(WorkerServices registry) {
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    return registry
        .control
        .runningExecutionTarget(
            fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel())
        .orElseThrow();
  }

  @Test
  @DisplayName(
      "Should credit a published media segment to the job attempt that uploaded it, and no"
          + " initialization segment")
  void shouldCreditAPublishedMediaSegmentToTheJobAttemptThatUploadedItAndNoInitializationSegment() {
    var events = new CapturingEventPublisher();
    var registry =
        WorkerServices.builder()
            .eventPublisher(events)
            .configuration(WorkerSessionServerConfiguration.builder().build())
            .meterRegistry(new SimpleMeterRegistry())
            .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
            .build();
    var workerRegistration = registration();
    var workerSessionId =
        registry.connections.register(
            WORKER_ID, workerRegistration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    var upload = uploadMetadata(workerSessionId, workerRegistration.getWorker(), job);

    registry.uploads.publishIfAuthorized(
        WORKER_ID,
        upload.toBuilder().setSegmentName(SegmentNames.INITIALIZATION_SEGMENT_NAME).build(),
        () -> SegmentPublication.PUBLISHED);
    registry.uploads.publishIfAuthorized(
        WORKER_ID,
        upload.toBuilder().setSegmentName(SegmentNames.mediaSegmentName(7)).build(),
        () -> SegmentPublication.PUBLISHED);

    assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class))
        .containsExactly(
            MediaSegmentPublishedEvent.builder()
                .streamSessionId(fromProto(job.getStreamSessionId()))
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel(job.getVariant().getVariantLabel())
                .segmentIndex(7)
                .executionTarget(
                    registry
                        .control
                        .runningExecutionTarget(
                            fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel())
                        .orElseThrow())
                .build());
  }

  @Test
  @DisplayName(
      "Should report each published media segment's production speed when the worker uploads it")
  void shouldReportEachPublishedMediaSegmentsProductionSpeedWhenTheWorkerUploadsIt() {
    var meterRegistry = new SimpleMeterRegistry();
    var registry = registryReportingTo(meterRegistry);
    var workerRegistration = registration();
    var workerSessionId =
        registry.connections.register(
            WORKER_ID, workerRegistration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    var metadata = uploadMetadata(workerSessionId, workerRegistration.getWorker(), job);

    registry.uploads.publishIfAuthorized(WORKER_ID, metadata, () -> SegmentPublication.PUBLISHED);
    registry.uploads.publishIfAuthorized(
        WORKER_ID,
        timedUploadMetadata(workerSessionId, workerRegistration.getWorker(), job),
        () -> SegmentPublication.PUBLISHED);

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
    var registry = registryReportingTo(meterRegistry);
    var workerRegistration = registration();
    var workerSessionId =
        registry.connections.register(
            WORKER_ID, workerRegistration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    registry.uploads.publishIfAuthorized(
        WORKER_ID,
        timedUploadMetadata(workerSessionId, workerRegistration.getWorker(), job),
        () -> SegmentPublication.PUBLISHED);

    registry.connections.disconnect(WORKER_ID, workerSessionId);
    assertThat(productionSpeed(meterRegistry)).isNull();
    registry.connections.register(
        WORKER_ID, registration(), collecting(new CopyOnWriteArrayList<>()));

    assertThat(productionSpeed(meterRegistry)).isNotNull();
    assertThat(productionSpeed(meterRegistry).count()).isZero();
  }

  @Test
  @DisplayName("Should report no production speed when a media segment took no production time")
  void shouldReportNoProductionSpeedWhenAMediaSegmentTookNoProductionTime() {
    var meterRegistry = new SimpleMeterRegistry();
    var registry = registryReportingTo(meterRegistry);
    var workerRegistration = registration();
    var workerSessionId =
        registry.connections.register(
            WORKER_ID, workerRegistration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();

    registry.uploads.publishIfAuthorized(
        WORKER_ID,
        timedUploadMetadata(workerSessionId, workerRegistration.getWorker(), job).toBuilder()
            .setProductionTime(protoSeconds(0))
            .build(),
        () -> SegmentPublication.PUBLISHED);

    assertThat(productionSpeed(meterRegistry).count()).isZero();
  }

  @Test
  @DisplayName(
      "Should report no production speed when the worker disconnects during the publication")
  void shouldReportNoProductionSpeedWhenTheWorkerDisconnectsDuringThePublication() {
    var meterRegistry = new SimpleMeterRegistry();
    var registry = registryReportingTo(meterRegistry);
    var workerRegistration = registration();
    var workerSessionId =
        registry.connections.register(
            WORKER_ID, workerRegistration, collecting(new CopyOnWriteArrayList<>()));
    var job = variantJob();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();

    var outcome =
        registry.uploads.publishIfAuthorized(
            WORKER_ID,
            timedUploadMetadata(workerSessionId, workerRegistration.getWorker(), job),
            () -> {
              registry.connections.disconnect(WORKER_ID, workerSessionId);
              return SegmentPublication.PUBLISHED;
            });

    assertThat(outcome).contains(SegmentPublication.PUBLISHED);
    assertThat(productionSpeed(meterRegistry)).isNull();
  }

  @Test
  @DisplayName(
      "Should report each worker's playback slots and the slots in use when a job attempt runs")
  void shouldReportEachWorkersPlaybackSlotsAndTheSlotsInUseWhenAJobAttemptRuns() {
    var meterRegistry = new SimpleMeterRegistry();
    var registry = registryReportingTo(meterRegistry);
    registry.connections.register(
        WORKER_ID,
        registration().toBuilder().setAvailableSlots(2).build(),
        collecting(new CopyOnWriteArrayList<>()));

    assertThat(registry.placement.dispatch(variantJob(), Optional.empty())).isPresent();

    assertThat(workerGauge(meterRegistry, "streamarr.streaming.playback_slots")).isEqualTo(2);
    assertThat(workerGauge(meterRegistry, "streamarr.streaming.playback_slots_in_use")).isOne();
  }

  @Test
  @DisplayName("Should leave copies out of the playback slots in use when copies and an encode run")
  void shouldLeaveCopiesOutOfThePlaybackSlotsInUseWhenCopiesAndAnEncodeRun() {
    var meterRegistry = new SimpleMeterRegistry();
    var registry = registryReportingTo(meterRegistry);
    registry.connections.register(
        WORKER_ID,
        registration(WORKER_ID, libx264Encoder()).toBuilder().setAvailableSlots(2).build(),
        collecting(new CopyOnWriteArrayList<>()));

    assertThat(registry.placement.dispatch(remuxJob(), Optional.empty())).isPresent();
    assertThat(
            registry.placement.dispatch(
                audioEncodeJob(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO), Optional.empty()))
        .isPresent();
    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isPresent();

    assertThat(workerGauge(meterRegistry, "streamarr.streaming.playback_slots_in_use")).isOne();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName(
      "Should ignore a stale disconnect after the worker connection was replaced when managing a connection")
  void shouldIgnoreAStaleDisconnectAfterTheWorkerConnectionWasReplacedWhenManagingConnection() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var staleObserver = new CancellableObserver();
    var staleSessionId = registry.connections.register(WORKER_ID, registration(), staleObserver);
    var freshResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(WORKER_ID, registration(), collecting(freshResponses));

    // The stale connection's server-side cancellation races the replacement registration; its
    // late disconnect must not evict the fresh connection or its jobs.
    registry.connections.disconnect(WORKER_ID, staleSessionId);

    assertThat(registry.placement.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
    assertThat(registry.placement.dispatch(variantJob(), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should ignore a stale result after the worker connection was replaced when managing a connection")
  void shouldIgnoreAStaleResultAfterTheWorkerConnectionWasReplacedWhenManagingConnection() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var staleSessionId =
        registry.connections.register(WORKER_ID, registration(), new CancellableObserver());
    registry.connections.register(
        WORKER_ID, registration(), collecting(new CopyOnWriteArrayList<>()));
    var replacementJob = variantJob();
    assertThat(registry.placement.dispatch(replacementJob, Optional.empty())).isPresent();

    var released =
        registry.reports.endReportedJobAttempt(
            WORKER_ID, staleSessionId, fromProto(replacementJob.getJobAttemptId()));

    assertThat(released).isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
    assertThat(
            registry.control.isRunning(
                fromProto(replacementJob.getStreamSessionId()),
                replacementJob.getVariant().getVariantLabel()))
        .isTrue();
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 99})
  @DisplayName(
      "Should occupy a slot without selecting an encoder when the overall mode is omitted or unknown")
  void shouldOccupyASlotWithoutSelectingAnEncoderWhenTheOverallModeIsOmittedOrUnknown(int mode) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var session =
        registry.connections.register(
            WORKER_ID, registration(WORKER_ID, 1), new CancellableObserver());
    var decision = encodeJob("h264").getDecision().toBuilder().setModeValue(mode).build();
    var job = variantJob().toBuilder().setDecision(decision).build();

    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, decision, Optional.empty()))
        .isOne();
    assertThat(registry.placement.dispatch(job, Optional.empty()))
        .contains(new VariantDispatch.UnknownMode());
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID, decision, Optional.empty()))
        .isZero();
    assertThat(registry.placement.eligibleWorkers(SOURCE_NAMESPACE_ID, decision, Optional.empty()))
        .containsExactly(new ExecutionTargetId(session.toString()));
    assertThat(
            registry.placement.dispatch(
                variantJob().toBuilder().setDecision(decision).build(), Optional.empty()))
        .isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, VideoMode.VIDEO_MODE_COPY_VALUE, 99})
  @DisplayName(
      "Should select an encoder without checking bit depth when the video mode does not say encode")
  void shouldSelectAnEncoderWithoutCheckingBitDepthWhenTheVideoModeDoesNotSayEncode(int mode) {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());
    var job = encodeJob("h264").toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setModeValue(mode).setOutputBitDepth(10);

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .hasSize(1);
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isOne();
    assertThat(registry.placement.dispatch(job.build(), Optional.empty()))
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
  }

  @Test
  @DisplayName(
      "Should count finite headroom but send a copy on a full worker when the copy has a pin")
  void shouldCountFiniteHeadroomButSendACopyOnAFullWorkerWhenTheCopyHasAPin() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var session =
        registry.connections.register(
            WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());
    var target = new ExecutionTargetId(session.toString());
    var pin = WorkerVerifiedEncoderFixture.libx264();
    var copy = copyJob(copyVideo());

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isOne();
    assertThat(
            registry.placement.dispatch(copy, Optional.of(WorkerVerifiedEncoderFixture.libx265())))
        .isEmpty();
    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.empty())).isPresent();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isZero();
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .containsExactly(target);
    assertThat(registry.placement.dispatchTo(target, copy, Optional.of(pin)))
        .contains(new VariantDispatch.Copy());
  }

  @Test
  @DisplayName(
      "Should check a pin's features only in queries when a copy declares an explicit video encode")
  void shouldCheckAPinsFeaturesOnlyInQueriesWhenACopyDeclaresAnExplicitVideoEncode() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());
    var pin = WorkerVerifiedEncoderFixture.libx264();
    var copy = copyJob(copyVideo().setMode(VideoMode.VIDEO_MODE_ENCODE).setOutputBitDepth(10));

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isEmpty();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, copy.getDecision(), Optional.of(pin)))
        .isZero();
    assertThat(registry.placement.dispatch(copy, Optional.of(pin)))
        .contains(new VariantDispatch.Copy());
    assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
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
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, av1Nvenc()), new CancellableObserver());
    var pin = RemoteEncoderBackendMapper.workerVerifiedEncoder(av1Nvenc()).orElseThrow();
    var job = encodeJob("av1").toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true).setCodecFamilyValue(family);

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pin)))
        .hasSize(1);
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pin)))
        .isOne();
    assertThat(registry.placement.dispatch(job.build(), Optional.of(pin)))
        .contains(new VariantDispatch.Encode(pin));
  }

  @Test
  @DisplayName(
      "Should keep the richer offer after a backend mismatch when the original pin lacks its extra feature")
  void shouldKeepTheRicherOfferAfterABackendMismatchWhenTheOriginalPinLacksItsExtraFeature() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var offer =
        libx264Encoder().toBuilder().addEncodeFeatures(VIDEO_ENCODE_FEATURE_TEN_BIT).build();
    var session =
        registry.connections.register(
            WORKER_ID, registration(WORKER_ID, offer), new CancellableObserver());
    var pin = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");
    assertThat(registry.placement.dispatch(job, Optional.of(pin)))
        .contains(new VariantDispatch.Encode(pin));

    registry.reports.checkReportedEncoderBackend(
        WORKER_ID, session, nvencStarted(job.getJobAttemptId()));

    assertThat(registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).advertised())
        .containsExactly(RemoteEncoderBackendMapper.workerVerifiedEncoder(offer).orElseThrow());
  }

  @Test
  @DisplayName("Should report the accepting worker's encoder when dispatching an encode")
  void shouldReportTheAcceptingWorkersEncoderWhenDispatchingAnEncode() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());

    var dispatched = registry.placement.dispatch(encodeJob("h264"), Optional.empty());

    assertThat(dispatched)
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
  }

  @Test
  @DisplayName("Should report no encoder when dispatching a stream copy")
  void shouldReportNoEncoderWhenDispatchingAStreamCopy() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());

    var dispatched =
        registry.placement.dispatch(
            variantJob().toBuilder().setDecision(streamCopyDecision()).build(), Optional.empty());

    assertThat(dispatched).contains(new VariantDispatch.Copy());
  }

  @Test
  @DisplayName(
      "Should dispatch a pinned encode only to a worker that advertises the pinned encoder backend")
  void shouldDispatchPinnedEncodeOnlyToWorkerThatAdvertisesPinnedEncoderBackend() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var nvencResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var libx264WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
        collecting(nvencResponses));
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");

    assertThat(registry.placement.dispatch(job, Optional.of(pinned))).isEmpty();

    registry.connections.register(
        libx264WorkerId,
        registration(libx264WorkerId, libx264Encoder()),
        new CancellableObserver());

    assertThat(registry.placement.dispatch(job, Optional.of(pinned)))
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
    assertThat(nvencResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should send a keyframe-verified pin only to a worker that advertises the encoder as keyframe-verified")
  void shouldSendKeyframeVerifiedPinOnlyToWorkerThatAdvertisesEncoderAsKeyframeVerified() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var unverifiedResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var verifiedWorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")),
        collecting(unverifiedResponses));
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = encodeJob("h264");

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isEmpty();
    assertThat(registry.placement.dispatch(job, Optional.of(pinned))).isEmpty();

    var verifiedWorkerSessionId =
        registry.connections.register(
            verifiedWorkerId,
            registration(verifiedWorkerId, libx264Encoder()),
            new CancellableObserver());

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .containsExactly(new ExecutionTargetId(verifiedWorkerSessionId.toString()));
    assertThat(registry.placement.dispatch(job, Optional.of(pinned)))
        .contains(new VariantDispatch.Encode(WorkerVerifiedEncoderFixture.libx264()));
    assertThat(unverifiedResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should send a pin without keyframe verification only to a worker that advertises the same flag")
  void shouldSendPinWithoutKeyframeVerificationOnlyToWorkerThatAdvertisesTheSameFlag() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    registry.connections.register(
        WORKER_ID, registration(WORKER_ID, libx264Encoder()), new CancellableObserver());

    var pinned = WorkerVerifiedEncoderFixture.libx264NotKeyframeVerified();

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isEmpty();
    assertThat(registry.placement.dispatch(encodeJob("h264"), Optional.of(pinned))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should send a pinned encode to a named target only when the target advertises the pinned encoder")
  void shouldSendPinnedEncodeToNamedTargetOnlyWhenTargetAdvertisesPinnedEncoder() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var nvencResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var libx264WorkerId = UUID.randomUUID();
    var nvencTarget =
        new ExecutionTargetId(
            registry
                .connections
                .register(
                    WORKER_ID,
                    registration(
                        WORKER_ID,
                        keyframeVerifiedHardwareEncoder(
                            VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
                    collecting(nvencResponses))
                .toString());
    var libx264Target =
        new ExecutionTargetId(
            registry
                .connections
                .register(
                    libx264WorkerId,
                    registration(libx264WorkerId, libx264Encoder()),
                    new CancellableObserver())
                .toString());
    var pinned = WorkerVerifiedEncoderFixture.libx264();

    assertThat(registry.placement.dispatchTo(nvencTarget, encodeJob("h264"), Optional.of(pinned)))
        .isEmpty();
    assertThat(registry.placement.dispatchTo(libx264Target, encodeJob("h264"), Optional.of(pinned)))
        .contains(new VariantDispatch.Encode(pinned));
    assertThat(nvencResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should list only workers that advertise the pinned encoder backend when finding execution targets")
  void shouldListOnlyWorkersThatAdvertisePinnedEncoderBackendWhenFindingExecutionTargets() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var libx264WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
        new CancellableObserver());
    var libx264WorkerSessionId =
        registry.connections.register(
            libx264WorkerId,
            registration(libx264WorkerId, libx264Encoder()),
            new CancellableObserver());

    var targets =
        registry.placement.eligibleWorkers(
            SOURCE_NAMESPACE_ID,
            encodeJob("h264").getDecision(),
            Optional.of(WorkerVerifiedEncoderFixture.libx264()));

    assertThat(targets).containsExactly(new ExecutionTargetId(libx264WorkerSessionId.toString()));
    assertThat(
            registry.placement.eligibleWorkers(
                UUID.randomUUID(),
                encodeJob("h264").getDecision(),
                Optional.of(WorkerVerifiedEncoderFixture.libx264())))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should count a pinned encode's free slots only on workers that advertise the pinned encoder backend")
  void shouldCountAPinnedEncodesFreeSlotsOnlyOnWorkersThatAdvertiseThePinnedEncoderBackend() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var libx264WorkerId = UUID.randomUUID();
    registry.connections.register(
        WORKER_ID,
        registration(
            WORKER_ID,
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
        new CancellableObserver());
    registry.connections.register(
        libx264WorkerId,
        registration(libx264WorkerId, libx264Encoder()),
        new CancellableObserver());
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var freeSlots =
        registry.placement.availableSlots(
            SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned));

    registry.placement.dispatch(encodeJob("h264"), Optional.of(pinned));

    assertThat(freeSlots).isOne();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isZero();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, encodeJob("h264").getDecision(), Optional.empty()))
        .isOne();
    assertThat(
            registry.placement.availableSlots(
                UUID.randomUUID(), encodeJob("h264").getDecision(), Optional.of(pinned)))
        .isZero();
  }

  @Test
  @DisplayName(
      "Should withdraw the worker's encoder for the codec family when a start report names another backend")
  void shouldWithdrawWorkersEncoderForCodecFamilyWhenStartReportNamesAnotherBackend() {
    var encode = RunningEncode.dispatch();

    encode
        .registry()
        .reports
        .checkReportedEncoderBackend(
            WORKER_ID, encode.workerSessionId(), nvencStarted(encode.job().getJobAttemptId()));

    assertThat(
            encode
                .registry()
                .placement
                .eligibleWorkers(
                    SOURCE_NAMESPACE_ID,
                    encodeJob("h264").getDecision(),
                    Optional.of(WorkerVerifiedEncoderFixture.libx264())))
        .isEmpty();
    assertThat(encode.registry().placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies())
        .doesNotContain("h264");
    assertThat(
            encode
                .registry()
                .placement
                .eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
        .containsExactly(new ExecutionTargetId(encode.workerSessionId().toString()));
  }

  @Test
  @DisplayName(
      "Should stop every encode whose start report names another backend after the worker's encoder was withdrawn")
  void shouldStopEveryEncodeWhoseStartReportNamesAnotherBackendAfterWorkersEncoderWasWithdrawn() {
    var registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var registration = registration(WORKER_ID, 2).toBuilder();
    registration.getCapabilitiesBuilder().addVideoEncoders(libx264Encoder());
    var workerSessionId =
        registry.connections.register(WORKER_ID, registration.build(), new CancellableObserver());
    var first = encodeJob("h264");
    var second = encodeJob("h264");
    assertThat(registry.placement.dispatch(first, Optional.empty())).isPresent();
    assertThat(registry.placement.dispatch(second, Optional.empty())).isPresent();

    registry.reports.checkReportedEncoderBackend(
        WORKER_ID, workerSessionId, nvencStarted(first.getJobAttemptId()));
    registry.reports.checkReportedEncoderBackend(
        WORKER_ID, workerSessionId, nvencStarted(second.getJobAttemptId()));

    assertThat(isRunning(registry, first)).isFalse();
    assertThat(isRunning(registry, second)).isFalse();
  }

  private static boolean isRunning(WorkerServices registry, VariantJob job) {
    return registry.control.isRunning(
        fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel());
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when a start report naming another backend comes from an unknown worker")
  void shouldKeepJobAttemptRunningWhenStartReportNamingAnotherBackendComesFromUnknownWorker() {
    var encode = RunningEncode.dispatch();

    encode
        .registry()
        .reports
        .checkReportedEncoderBackend(
            UUID.randomUUID(),
            encode.workerSessionId(),
            nvencStarted(encode.job().getJobAttemptId()));

    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when a start report naming another backend comes from a replaced worker session")
  void shouldKeepJobAttemptRunningWhenStartReportNamingAnotherBackendComesFromReplacedSession() {
    var encode = RunningEncode.dispatch();

    encode
        .registry()
        .reports
        .checkReportedEncoderBackend(
            WORKER_ID, UUID.randomUUID(), nvencStarted(encode.job().getJobAttemptId()));

    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when a start report naming another backend names an unknown job attempt")
  void shouldKeepJobAttemptRunningWhenStartReportNamingAnotherBackendNamesUnknownJobAttempt() {
    var encode = RunningEncode.dispatch();

    encode
        .registry()
        .reports
        .checkReportedEncoderBackend(
            WORKER_ID, encode.workerSessionId(), nvencStarted(toProto(UUID.randomUUID())));

    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should publish an encode attempt's upload once its start report names the dispatched encoder backend")
  void shouldPublishEncodeAttemptsUploadOnceItsStartReportNamesDispatchedEncoderBackend()
      throws Exception {
    var encode = RunningEncode.dispatch();

    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    try (var publication =
        BoundedTask.start(() -> encode.publishInitializationSegment(published))) {
      await().atMost(bound).until(publication::isWaiting);
      encode
          .registry()
          .reports
          .checkReportedEncoderBackend(
              WORKER_ID, encode.workerSessionId(), libx264Started(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound)).contains(SegmentPublication.PUBLISHED);
    }

    assertThat(published).isTrue();
    assertThat(encode.isRunning()).isTrue();
  }

  @Test
  @DisplayName(
      "Should refuse an encode attempt's upload that overtakes a start report naming another backend")
  void shouldRefuseEncodeAttemptsUploadThatOvertakesStartReportNamingAnotherBackend()
      throws Exception {
    var encode = RunningEncode.dispatch();
    var published = new AtomicBoolean();

    var bound = Duration.ofSeconds(5);
    try (var publication =
        BoundedTask.start(() -> encode.publishInitializationSegment(published))) {
      await().atMost(bound).until(publication::isWaiting);
      encode
          .registry()
          .reports
          .checkReportedEncoderBackend(
              WORKER_ID, encode.workerSessionId(), nvencStarted(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound)).isEmpty();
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

    assertThat(encode.publishInitializationSegment(published)).isEmpty();

    assertThat(published).isFalse();
    assertThat(encode.isRunning()).isTrue();

    encode
        .registry()
        .reports
        .checkReportedEncoderBackend(
            WORKER_ID, encode.workerSessionId(), libx264Started(encode.job().getJobAttemptId()));
    assertThat(encode.publishInitializationSegment(published))
        .contains(SegmentPublication.PUBLISHED);
    assertThat(published).isTrue();
  }

  @Test
  @DisplayName("Should free the encode and wake playback when failure classification throws")
  void shouldFreeTheEncodeAndWakePlaybackWhenFailureClassificationThrows() throws Exception {
    var encode = RunningEncode.dispatch();
    var registry = encode.registry();
    var session = encode.workerSessionId();
    var job = encode.job();
    var stream = fromProto(job.getStreamSessionId());
    var published = new AtomicBoolean();
    var bound = Duration.ofSeconds(5);
    var failure = new IllegalStateException("classification failed");
    try (var wake = encode.held().nextWake(stream, job.getVariant().getVariantLabel());
        var upload = BoundedTask.start(() -> encode.publishInitializationSegment(published))) {
      await().atMost(bound).until(upload::isWaiting);
      var failed = mock(JobAttemptFailed.class);
      when(failed.getJobAttemptId()).thenReturn(job.getJobAttemptId());
      when(failed.getFailure())
          .thenAnswer(
              _ -> {
                assertThat(upload.await(bound)).isEmpty();
                assertThat(wake.await(Duration.ZERO)).isFalse();
                throw failure;
              });

      assertThatThrownBy(() -> registry.reports.failJobAttempt(WORKER_ID, session, failed))
          .isSameAs(failure);
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(published).isFalse();
      assertThat(encode.isRunning()).isFalse();
      assertThat(registry.jobs.terminalFailure(stream)).isEmpty();
      assertThat(encode.events().getEventsOfType(TerminalTranscodeFailureEvent.class)).isEmpty();
      assertThat(
              registry.reports.endReportedJobAttempt(
                  WORKER_ID, session, fromProto(job.getJobAttemptId())))
          .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
      assertThat(registry.placement.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    } finally {
      registry.connections.close();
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
    try (var publication =
        BoundedTask.start(() -> encode.publishInitializationSegment(published))) {
      await().atMost(bound).until(publication::isWaiting);
      encode
          .registry()
          .control
          .stopVariant(
              fromProto(encode.job().getStreamSessionId()),
              encode.job().getVariant().getVariantLabel(),
              fromProto(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound)).isEmpty();
    }

    encode
        .registry()
        .reports
        .checkReportedEncoderBackend(
            WORKER_ID, encode.workerSessionId(), libx264Started(encode.job().getJobAttemptId()));
    assertThat(encode.publishInitializationSegment(published)).isEmpty();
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
    try (var publication =
        BoundedTask.start(() -> encode.publishInitializationSegment(published))) {
      await().atMost(bound).until(publication::isWaiting);
      encode.registry().connections.disconnect(WORKER_ID, encode.workerSessionId());

      assertThat(publication.await(bound)).isEmpty();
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
    try (var publication =
        BoundedTask.start(() -> encode.publishInitializationSegment(published))) {
      await().atMost(bound).until(publication::isWaiting);
      encode
          .registry()
          .reports
          .endReportedJobAttempt(
              WORKER_ID, encode.workerSessionId(), fromProto(encode.job().getJobAttemptId()));

      assertThat(publication.await(bound)).isEmpty();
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
      WorkerServices registry,
      UUID workerSessionId,
      WorkerIdentity worker,
      VariantJob job,
      HeldSegmentRequests held,
      CapturingEventPublisher events) {

    private static RunningEncode dispatch() {
      return dispatch(WorkerSessionServerConfiguration.builder().build());
    }

    private static RunningEncode dispatch(WorkerSessionServerConfiguration configuration) {
      var held = new HeldSegmentRequests(new SimpleMeterRegistry());
      var events = new CapturingEventPublisher();
      var registry =
          WorkerServices.builder()
              .eventPublisher(events)
              .configuration(configuration)
              .meterRegistry(new SimpleMeterRegistry())
              .heldRequests(held)
              .build();
      var workerRegistration = registration(WORKER_ID, libx264Encoder());
      var workerSessionId =
          registry.connections.register(WORKER_ID, workerRegistration, new CancellableObserver());
      var job = encodeJob("h264");
      assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
      return RunningEncode.builder()
          .registry(registry)
          .workerSessionId(workerSessionId)
          .worker(workerRegistration.getWorker())
          .job(job)
          .held(held)
          .events(events)
          .build();
    }

    private boolean isRunning() {
      return registry.control.isRunning(
          fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel());
    }

    private Optional<SegmentPublication> publishInitializationSegment(AtomicBoolean published) {
      return registry.uploads.publishIfAuthorized(
          WORKER_ID,
          uploadMetadata(workerSessionId, worker, job),
          () -> {
            published.set(true);
            return SegmentPublication.PUBLISHED;
          });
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

  private static VariantJob variantJob() {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .build();
  }

  private static WorkerServices registryReportingTo(SimpleMeterRegistry meterRegistry) {
    return WorkerServices.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(WorkerSessionServerConfiguration.builder().build())
        .meterRegistry(meterRegistry)
        .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
        .build();
  }

  // java.time.Duration and the protobuf Duration share a simple name.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration protoSeconds(long seconds) {
    return com.google.protobuf.Duration.newBuilder().setSeconds(seconds).build();
  }

  private static SegmentUploadMetadata timedUploadMetadata(
      UUID workerSessionId, WorkerIdentity worker, VariantJob job) {
    return uploadMetadata(workerSessionId, worker, job).toBuilder()
        .setMediaDuration(protoSeconds(6))
        .setProductionTime(protoSeconds(2))
        .build();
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

  private static SegmentUploadMetadata uploadMetadata(
      UUID workerSessionId, WorkerIdentity worker, VariantJob job) {
    return SegmentUploadMetadata.newBuilder()
        .setWorkerSessionId(toProto(workerSessionId))
        .setWorker(worker)
        .setJobAttemptId(job.getJobAttemptId())
        .setStreamSessionId(job.getStreamSessionId())
        .setJobId(job.getJobId())
        .setVariantLabel(job.getVariant().getVariantLabel())
        .build();
  }

  /** Holds the dispatcher inside its StartVariant send until the test releases it. */
  private static final class GatedDispatchObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final CountDownLatch dispatchReached = new CountDownLatch(1);
    private final CountDownLatch dispatchRelease = new CountDownLatch(1);
    private final List<CommandCase> commands = new ArrayList<>();
    private boolean reject;

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      commands.add(value.getCommandCase());
      if (!value.hasStartVariant()) {
        return;
      }

      dispatchReached.countDown();
      try {
        assertThat(dispatchRelease.await(5, TimeUnit.SECONDS))
            .as("the test released the gated StartVariant send")
            .isTrue();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }

      if (reject) {
        throw Status.CANCELLED.asRuntimeException();
      }
    }

    @Override
    public void onError(Throwable throwable) {
      // The connection under test is closed by the registry; nothing to assert here.
    }

    @Override
    public void onCompleted() {
      // The connection under test is closed by the registry; nothing to assert here.
    }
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
    private boolean reject;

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

      if (reject) {
        throw new IllegalStateException("Acceptance failed");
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

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      if (value.hasSessionAccepted()) {
        throw Status.CANCELLED.withDescription("acknowledgement rejected").asRuntimeException();
      }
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
