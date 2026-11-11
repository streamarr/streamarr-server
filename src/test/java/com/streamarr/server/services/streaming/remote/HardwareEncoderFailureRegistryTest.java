package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.streaming.VariantWakes;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// ADR 0044: a hardware encoder that fails during a stream sends the requested variant to the
// software encoder of the same codec family, on the failed worker first.
@Tag("UnitTest")
@DisplayName("Hardware Encoder Failure Registry Tests")
class HardwareEncoderFailureRegistryTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final WorkerVerifiedVideoEncoder H264_NVENC =
      keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc");
  private static final WorkerVerifiedVideoEncoder LIBX264 =
      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264").toBuilder()
          .setKeyframeVerified(true)
          .build();
  private static final WorkerVerifiedVideoEncoder LIBSVTAV1 =
      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1");

  private static final UUID VERIFIED_LIBX264_WORKER_ID =
      UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID UNVERIFIED_LIBX264_WORKER_ID =
      UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static final com.streamarr.server.domain.streaming.TranscodeDecision SOFTWARE_H264 =
      StreamSessionFixture.fullTranscodeDecision("h264").toBuilder()
          .encodeCodecProfile(Optional.of(EncodeCodecProfile.H264_HIGH))
          .softwareEncoder(true)
          .build();

  private static final WorkerVerifiedEncoder PINNED_LIBX264 =
      WorkerVerifiedEncoder.builder()
          .backend(
              EncoderBackend.builder()
                  .codecFamily("h264")
                  .encoder("libx264")
                  .kind(EncoderBackend.Kind.SOFTWARE)
                  .build())
          .keyframeVerified(true)
          .build();

  private static final WorkerVerifiedEncoder PINNED_NVENC =
      WorkerVerifiedEncoder.builder()
          .backend(
              EncoderBackend.builder()
                  .codecFamily("h264")
                  .encoder("h264_nvenc")
                  .kind(EncoderBackend.Kind.HARDWARE)
                  .build())
          .keyframeVerified(true)
          .build();

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions().eventPublisher(events).meterRegistry(meterRegistry));
  private final WorkerSessions sessions = listener.sessions();

  @Test
  @DisplayName(
      "Should run a software encode on the software encoder when the worker also"
          + " offers a hardware encoder for the family")
  void
      shouldRunASoftwareEncodeOnTheSoftwareEncoderWhenTheWorkerAlsoOffersAHardwareEncoderForTheFamily() {
    var workerId = UUID.randomUUID();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    ReportingWorker.connect(listener, nvencWorker(workerId, 2), collecting(responses));

    var dispatched = sessions.dispatch(registered(h264Encode(true)), Optional.empty());

    assertThat(dispatched)
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(PINNED_LIBX264));
    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, h264Encode(true).getDecision(), Optional.of(PINNED_LIBX264)))
        .isOne();
  }

  @Test
  @DisplayName(
      "Should refuse a software encode when the worker lists no software encoder for the family")
  void shouldRefuseASoftwareEncodeWhenTheWorkerListsNoSoftwareEncoderForTheFamily() {
    var workerId = UUID.randomUUID();
    var registration = nvencWorker(workerId, 1).toBuilder();
    registration.getCapabilitiesBuilder().clearSoftwareVideoEncoders();
    ReportingWorker.connect(
        listener, registration.build(), collecting(new CopyOnWriteArrayList<>()));

    assertThat(sessions.dispatch(registered(h264Encode(true)), Optional.empty())).isEmpty();
    assertThat(
            sessions.availableSlots(
                SOURCE_NAMESPACE_ID, h264Encode(true).getDecision(), Optional.empty()))
        .isZero();
  }

  @Test
  @DisplayName(
      "Should publish the hardware encoder failure and keep the stream session going when a"
          + " hardware encode fails")
  void
      shouldPublishTheHardwareEncoderFailureAndKeepTheStreamSessionGoingWhenAHardwareEncodeFails() {
    var workerId = UUID.randomUUID();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 1), collecting(new CopyOnWriteArrayList<>()));
    var job = h264Encode(false);
    sessions.dispatch(registered(job), Optional.empty());

    worker.reportFailed(hardwareFailure(job));

    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class))
        .containsExactly(
            HardwareEncoderFailedEvent.builder()
                .registration(reg(fromProto(job.getStreamSessionId())))
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel("720p")
                .build());
    assertThat(sessions.terminalFailure(reg(fromProto(job.getStreamSessionId())), "720p"))
        .isEmpty();
    assertThat(sessions.dispatch(registered(h264Encode(false)), Optional.empty())).isPresent();
  }

  @Test
  @DisplayName("Should publish nothing when a software encode reports a hardware encoder failure")
  void shouldPublishNothingWhenASoftwareEncodeReportsAHardwareEncoderFailure() {
    var workerId = UUID.randomUUID();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 1), collecting(new CopyOnWriteArrayList<>()));
    var job = h264Encode(true);
    sessions.dispatch(registered(job), Optional.empty());

    worker.reportFailed(hardwareFailure(job));

    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class)).isEmpty();
    assertThat(sessions.hasHardwareEncoderFailed(reg(fromProto(job.getStreamSessionId())), "720p"))
        .isFalse();
  }

  // The same two workers in the same order each time: only the first lists a keyframe-verified
  // libx264, so the other worker's offer would keep the continuation off the failed worker.
  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  @DisplayName(
      "Should send the software continuation on the encoder a stream session chooses to the worker"
          + " whose hardware encoder failed when both workers have room")
  void shouldSendTheSoftwareContinuationOnTheChosenEncoderToTheWorkerWhoseHardwareEncoderFailed(
      int failing) {
    var responses =
        List.of(
            new CopyOnWriteArrayList<EstablishWorkerSessionResponse>(),
            new CopyOnWriteArrayList<EstablishWorkerSessionResponse>());
    var workers =
        List.of(
            ReportingWorker.connect(
                listener,
                nvencWorker(VERIFIED_LIBX264_WORKER_ID, libx264Verified(true)),
                collecting(responses.get(0))),
            ReportingWorker.connect(
                listener,
                nvencWorker(UNVERIFIED_LIBX264_WORKER_ID, libx264Verified(false)),
                collecting(responses.get(1))));
    var failed = h264Encode(false);
    sessions.dispatchTo(
        workers.get(failing).executionTarget(), registered(failed), Optional.empty());
    workers.get(failing).reportFailed(hardwareFailure(failed));
    responses.forEach(List::clear);
    var continuation = h264Encode(true);
    var chosen =
        sessions
            .encoders(SOURCE_NAMESPACE_ID, FREE_NOW, continuation.getDecision())
            .preferredFor(SOFTWARE_H264);

    sessions.dispatch(registered(continuation), chosen);

    assertThat(chosen).map(WorkerVerifiedEncoder::keyframeVerified).contains(failing == 0);
    assertThat(responses.get(failing)).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(responses.get(1 - failing))
        .noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName(
      "Should stop offering the hardware encoder and offer it again when the worker's"
          + " offered encoders change")
  void shouldStopOfferingTheHardwareEncoderAndOfferItAgainWhenTheWorkersOfferedEncodersChange() {
    var workerId = UUID.randomUUID();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 1), collecting(new CopyOnWriteArrayList<>()));

    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());

    var withdrawnInventory = sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);
    assertThat(withdrawnInventory.hardwareCodecFamilies()).isEmpty();
    assertThat(withdrawnInventory.codecFamilies()).containsExactly("h264");

    worker.reportVideoEncoders(
        VideoEncodersChanged.newBuilder().addVideoEncoders(H264_NVENC).build());

    var returned = sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);
    assertThat(returned.hardwareCodecFamilies()).containsExactly("h264");
    assertThat(returned.offersFor("h264"::equals)).isEqualTo(withdrawnInventory.advertised());
  }

  // No code runs between the replacement's removal and its additions, so no test can park a reader
  // there; the readers race many replacements instead. Reads that see both states of the changing
  // family witness the overlap, and every read must see the kept encoder.
  @Test
  @DisplayName(
      "Should keep offering an encoder that every replacement keeps when another"
          + " family's encoder changes")
  void shouldKeepOfferingAnEncoderThatEveryReplacementKeepsWhenAnotherFamilysEncoderChanges()
      throws Exception {
    var workerId = UUID.randomUUID();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 1), collecting(new CopyOnWriteArrayList<>()));
    var changes =
        List.of(
            VideoEncodersChanged.newBuilder()
                .addVideoEncoders(H264_NVENC)
                .addVideoEncoders(LIBSVTAV1)
                .build(),
            VideoEncodersChanged.newBuilder().addVideoEncoders(H264_NVENC).build());
    var reading = new CountDownLatch(1);
    var readsWithAv1 = 0;
    var readsWithoutAv1 = 0;
    var readsWithoutH264 = 0;

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var replacements =
          executor.submit(() -> {
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
            for (var i = 0; i < 20_000; i++) {
              worker.reportVideoEncoders(changes.get(i % 2));
            }

            return null;
          });
      while (!replacements.isDone()) {
        var offered = sessions.encoders(SOURCE_NAMESPACE_ID, VERIFIED);
        readsWithoutH264 += offered.hardwareCodecFamilies().contains("h264") ? 0 : 1;
        readsWithAv1 += offered.codecFamilies().contains("av1") ? 1 : 0;
        readsWithoutAv1 += offered.codecFamilies().contains("av1") ? 0 : 1;
        reading.countDown();
      }

      replacements.get(30, TimeUnit.SECONDS);
    }

    assertThat(readsWithAv1).isPositive();
    assertThat(readsWithoutAv1).isPositive();
    assertThat(readsWithoutH264).isZero();
  }

  @Test
  @DisplayName(
      "Should keep the offered encoders when a change lists one codec family twice or names an"
          + " ended worker session")
  void shouldKeepTheOfferedEncodersWhenAChangeListsOneFamilyTwiceOrNamesAnEndedSession() {
    var workerId = UUID.randomUUID();
    var endedSession = ReportingWorker.connect(listener, nvencWorker(workerId, 1));
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 1), collecting(new CopyOnWriteArrayList<>()));
    var offered = sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);

    worker.reportVideoEncoders(
        VideoEncodersChanged.newBuilder()
            .addVideoEncoders(LIBX264)
            .addVideoEncoders(H264_NVENC)
            .build());
    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW)).isEqualTo(offered);
    endedSession.reportVideoEncoders(
        VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());

    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW)).isEqualTo(offered);
    assertThat(offered.hardwareCodecFamilies()).containsExactly("h264");
  }

  @Test
  @DisplayName(
      "Should keep a variant pinned to the software encoder when the worker's"
          + " hardware encoder is offered again")
  void shouldKeepAVariantPinnedToTheSoftwareEncoderWhenTheWorkersHardwareEncoderIsOfferedAgain() {
    var workerId = UUID.randomUUID();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var worker = ReportingWorker.connect(listener, nvencWorker(workerId, 2), collecting(responses));
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    var admitted = sessions.dispatch(registered(h264Encode(false)), Optional.empty());
    worker.reportVideoEncoders(
        VideoEncodersChanged.newBuilder().addVideoEncoders(H264_NVENC).build());
    responses.clear();

    var seek = sessions.dispatch(registered(h264Encode(false)), Optional.of(PINNED_LIBX264));

    assertThat(admitted)
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(PINNED_LIBX264));
    assertThat(seek)
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(PINNED_LIBX264));
    assertThat(responses)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob().getDecision().getVideo())
        .extracting(VideoDecision::getSoftwareEncoder)
        .isEqualTo(true);
  }

  @Test
  @DisplayName(
      "Should ask for the software encoder when the worker counts it, so a hardware encoder that"
          + " returns before the worker reads the job does not run it")
  void shouldAskForTheSoftwareEncoderWhenTheWorkerCountsIt() {
    var workerId = UUID.randomUUID();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var worker = ReportingWorker.connect(listener, nvencWorker(workerId, 1), collecting(responses));
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    responses.clear();

    sessions.dispatch(registered(h264Encode(false)), Optional.empty());

    assertThat(responses)
        .singleElement()
        .extracting(response -> response.getStartVariant().getJob().getDecision().getVideo())
        .extracting(VideoDecision::getSoftwareEncoder)
        .isEqualTo(true);
  }

  @Test
  @DisplayName(
      "Should name the encoder that the start command was sent for when the worker's encoders"
          + " change once it is sent")
  void shouldNameTheEncoderThatTheStartCommandWasSentForWhenTheEncodersChangeOnceItIsSent() {
    var workerId = UUID.randomUUID();
    var onStart = new AtomicReference<Runnable>(() -> {});
    var worker =
        ReportingWorker.connect(listener, nvencWorker(workerId, 1), runningOnStart(onStart));
    onStart.set(() ->
        worker.reportVideoEncoders(
            VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build()));

    var dispatched = sessions.dispatch(registered(h264Encode(false)), Optional.empty());

    assertThat(dispatched)
        .map(JobDispatch.Dispatched::dispatch)
        .contains(new VariantDispatch.Encode(PINNED_NVENC));
  }

  @Test
  @DisplayName(
      "Should hold the variant's hardware encoder failure until its stream session ends when its"
          + " hardware encode fails")
  void
      shouldHoldTheVariantsHardwareEncoderFailureUntilItsStreamSessionEndsWhenItsHardwareEncodeFails() {
    var workerId = UUID.randomUUID();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 1), collecting(new CopyOnWriteArrayList<>()));
    var job = h264Encode(false);
    var streamSessionId = fromProto(job.getStreamSessionId());
    sessions.dispatch(registered(job), Optional.empty());

    worker.reportFailed(hardwareFailure(job));

    assertThat(sessions.hasHardwareEncoderFailed(reg(streamSessionId), "720p")).isTrue();
    assertThat(sessions.hasHardwareEncoderFailed(reg(streamSessionId), "480p")).isFalse();
    sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId));
    assertThat(sessions.hasHardwareEncoderFailed(reg(streamSessionId), "720p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should know the hardware encoder failure of both variants when the hardware encodes of both"
          + " fail")
  void shouldKnowTheHardwareEncoderFailureOfBothVariantsWhenTheHardwareEncodesOfBothFail() {
    var worker = ReportingWorker.connect(listener, nvencWorker(UUID.randomUUID(), 2));
    var streamSessionId = UUID.randomUUID();
    var video = h264Encode(false).getDecision().getVideo();
    for (var label : List.of("720p", "480p")) {
      var job = encodeOf(streamSessionId, label, video);
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
      worker.reportFailed(hardwareFailure(job));
    }

    assertThat(sessions.hasHardwareEncoderFailed(reg(streamSessionId), "720p")).isTrue();
    assertThat(sessions.hasHardwareEncoderFailed(reg(streamSessionId), "480p")).isTrue();
  }

  // The server takes other locks for a start in software than for a failure or for recovery.
  @Test
  @DisplayName(
      "Should know both failures of a stream session when a worker refuses an encode while the"
          + " server records a hardware encoder failure")
  void shouldKnowBothFailuresWhenAWorkerRefusesAnEncodeWhileTheServerRecordsAHardwareFailure()
      throws Exception {
    var encodes = new EncodesOnTwoWorkers();

    encodes.recordAHardwareFailureDuring(() -> BoundedTask.start(encodes::refuse));

    assertThat(encodes.hasHardwareFailure()).isTrue();
    assertThat(encodes.takeRefusal()).contains(encodes.full.executionTarget());
  }

  @Test
  @DisplayName(
      "Should know the hardware encoder failure of a stream session when recovery takes a refused"
          + " encode while the server records the failure")
  void shouldKnowTheHardwareFailureWhenRecoveryTakesARefusedEncodeWhileTheServerRecordsIt()
      throws Exception {
    var encodes = new EncodesOnTwoWorkers();
    encodes.refuse();

    var taken = encodes.recordAHardwareFailureDuring(() -> BoundedTask.start(encodes::takeRefusal));

    assertThat(taken).contains(encodes.full.executionTarget());
    assertThat(encodes.hasHardwareFailure()).isTrue();
  }

  // Two encodes of one stream session. The worker of the first one withdrew its hardware encoder,
  // so its start in software is a hardware encoder failure. The other worker can refuse its encode.
  private final class EncodesOnTwoWorkers {
    private final UUID streamSessionId = UUID.randomUUID();
    private final VariantSpec variant = mock(VariantSpec.class, delegatesTo(variant("720p")));
    private final ReportingWorker withdrawing;
    private final ReportingWorker full;
    private final VariantJob inSoftware;
    private final VariantJob refused;

    private EncodesOnTwoWorkers() {
      var video = h264Encode(false).getDecision().getVideo();
      inSoftware = encodeOf(streamSessionId, "720p", video).toBuilder().setVariant(variant).build();
      refused = encodeOf(streamSessionId, "480p", video);
      withdrawing = connectAndStart(inSoftware);
      full = connectAndStart(refused);
      withdrawing.reportVideoEncoders(
          VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    }

    // The earlier worker has no free job slot, so the encode starts on the new one.
    private ReportingWorker connectAndStart(VariantJob job) {
      var worker = ReportingWorker.connect(listener, nvencWorker(UUID.randomUUID(), 1));
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
      return worker;
    }

    // Starts the task within the record, which goes on once the task has ended or waits for it.
    private <T> T recordAHardwareFailureDuring(Supplier<BoundedTask<T>> start) throws Exception {
      var started = new CompletableFuture<BoundedTask<T>>();
      onceDuringTheRecord(
          variant,
          () -> {
            var task = start.get();
            started.complete(task);
            await().atMost(BOUND).until(() -> task.isDone() || task.isBlockedOnAMonitor());
          });

      withdrawing.reportStarted(startedOn(inSoftware, LIBX264));

      assertThat(started).isCompleted();
      return started.join().await(BOUND);
    }

    private void refuse() {
      full.reportFailed(refusedAsFull(refused));
    }

    private Optional<ExecutionTargetId> takeRefusal() {
      return sessions.takeStartRefusedAsFull(
          reg(streamSessionId), fromProto(refused.getJobAttemptId()));
    }

    private boolean hasHardwareFailure() {
      return sessions.hasHardwareEncoderFailed(reg(streamSessionId), "720p");
    }
  }

  // The worker withdrew NVENC before it read a job sent for NVENC without the software flag, so it
  // ran the job on its software encoder, as the contract lets it (ADR 0044).
  @Test
  @DisplayName(
      "Should mark and publish the hardware encoder failure when a worker that withdrew its"
          + " hardware encoder starts a job sent for it on the software encoder")
  void shouldMarkAndPublishTheHardwareEncoderFailureWhenAWithdrawnHardwareJobStartsInSoftware() {
    var workerId = UUID.randomUUID();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(workerId, 2), collecting(new CopyOnWriteArrayList<>()));
    var job = h264Encode(false);
    var streamSessionId = fromProto(job.getStreamSessionId());
    sessions.dispatch(registered(job), Optional.empty());
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());

    worker.reportStarted(startedOn(job, LIBX264));

    assertThat(sessions.hasHardwareEncoderFailed(reg(streamSessionId), "720p")).isTrue();
    assertThat(sessions.isRunning(reg(streamSessionId), "720p")).isFalse();
    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class))
        .containsExactly(
            HardwareEncoderFailedEvent.builder()
                .registration(reg(streamSessionId))
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel("720p")
                .build());
    assertThat(
            meterRegistry.get("streamarr.streaming.encoder_backend_mismatches").counter().count())
        .isZero();
  }

  @Test
  @DisplayName("Should ignore a software start when disconnect drains the hardware attempt first")
  void shouldIgnoreASoftwareStartWhenDisconnectDrainsTheHardwareAttemptFirst() {
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(UUID.randomUUID(), 1), collecting(new CopyOnWriteArrayList<>()));
    var job = h264Encode(false);
    assertThat(sessions.dispatch(registered(job), Optional.of(PINNED_NVENC))).isPresent();
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).hardwareCodecFamilies()).isEmpty();

    // Disconnect can drain a job while the start report is being read under the connection monitor.
    var started = mock(JobAttemptStarted.class);
    when(started.getJobAttemptId()).thenReturn(job.getJobAttemptId());
    when(started.hasEncoderBackend()).thenReturn(true);
    when(started.getEncoderBackend())
        .thenAnswer(_ -> {
          BoundedTask.runWithin(Duration.ofSeconds(5), worker::disconnect);
          return LIBX264.getBackend();
        });
    worker.reportStarted(started);

    assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
    assertThat(sessions.hasHardwareEncoderFailed(reg(fromProto(job.getStreamSessionId())), "720p"))
        .isFalse();
    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should know no hardware encoder failure of the restarted stream session when a hardware"
          + " encode of the earlier start fails")
  void shouldKnowNoHardwareEncoderFailureOfTheRestartWhenAnEncodeOfTheEarlierStartFails() {
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(UUID.randomUUID(), 1), collecting(new CopyOnWriteArrayList<>()));
    var earlier = registered(h264Encode(false));
    sessions.dispatch(earlier, Optional.empty());

    worker.reportFailed(hardwareFailure(earlier.job()));

    var restart = StreamSessionRegistration.forStartOf(earlier.registration().streamSessionId());
    assertThat(sessions.hasHardwareEncoderFailed(earlier.registration(), "720p")).isTrue();
    assertThat(sessions.hasHardwareEncoderFailed(restart, "720p")).isFalse();
  }

  // The replacement drains the reporting worker session, so the end of the stream session finds no
  // job attempt to stop and does not wait for the report.
  @Test
  @DisplayName(
      "Should keep no hardware encoder failure of an ended stream session when its worker is"
          + " replaced before the server records the failure")
  void shouldKeepNoHardwareEncoderFailureWhenItsWorkerIsReplacedBeforeTheServerRecordsIt() {
    var workerId = UUID.randomUUID();
    var worker = ReportingWorker.connect(listener, nvencWorker(workerId, 1));
    var video = observedHardwareEncode();
    var dispatched = registered(encodeOf(UUID.randomUUID(), "720p", video));
    assertThat(sessions.dispatch(dispatched, Optional.empty())).isPresent();
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    beforeTheRecord(
        video,
        () ->
            BoundedTask.runWithin(
                BOUND,
                () -> {
                  ReportingWorker.connect(listener, nvencWorker(workerId, 1));
                  sessions.stopStreamSessionAndForgetFailures(dispatched.registration());
                }));

    worker.reportStarted(startedOn(dispatched.job(), LIBX264));

    assertThat(sessions.hasHardwareEncoderFailed(dispatched.registration(), "720p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should publish no second hardware encoder failure of a variant when the worker of its other"
          + " job attempt is replaced before the server records the failure")
  void shouldPublishNoSecondFailureOfAVariantWhenTheWorkerOfItsOtherJobAttemptIsReplacedFirst() {
    var workerId = UUID.randomUUID();
    var worker = ReportingWorker.connect(listener, nvencWorker(workerId, 1));
    var video = observedHardwareEncode();
    var replaced = registered(encodeOf(UUID.randomUUID(), "720p", video));
    assertThat(sessions.dispatch(replaced, Optional.empty())).isPresent();
    var failed = failAnotherJobAttemptOf(replaced);
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    beforeTheRecord(
        video,
        () ->
            BoundedTask.runWithin(
                BOUND, () -> ReportingWorker.connect(listener, nvencWorker(workerId, 1))));

    worker.reportStarted(startedOn(replaced.job(), LIBX264));

    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class))
        .extracting(HardwareEncoderFailedEvent::jobAttemptId)
        .containsExactly(failed);
    assertThat(sessions.hasHardwareEncoderFailed(replaced.registration(), "720p")).isTrue();
  }

  // On a worker of its own, as the first one has no free job slot.
  private UUID failAnotherJobAttemptOf(StreamSessionJob running) {
    var worker = ReportingWorker.connect(listener, nvencWorker(UUID.randomUUID(), 1));
    var another =
        h264Encode(false).toBuilder()
            .setStreamSessionId(running.job().getStreamSessionId())
            .build();
    var dispatched = new StreamSessionJob(running.registration(), another);
    assertThat(sessions.dispatch(dispatched, Optional.empty())).isPresent();
    worker.reportFailed(hardwareFailure(another));
    return fromProto(another.getJobAttemptId());
  }

  // The end of the stream session has found both job attempts and stops one of them when the worker
  // reports that the other one runs in software.
  @Test
  @DisplayName(
      "Should keep no hardware encoder failure of an ended stream session when a job attempt starts"
          + " in software while the stream session ends")
  void shouldKeepNoHardwareEncoderFailureWhenAJobAttemptStartsInSoftwareWhileItsStreamSessionEnds()
      throws Exception {
    var afterStop = new AtomicReference<Consumer<Uuid>>();
    var worker =
        ReportingWorker.connect(
            listener, nvencWorker(UUID.randomUUID(), 2), runningOnFirstStop(afterStop));
    var streamSessionId = UUID.randomUUID();
    var video = observedHardwareEncode();
    var jobs =
        Stream.of("720p", "480p").map(label -> encodeOf(streamSessionId, label, video)).toList();
    for (var job : jobs) {
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    }

    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    var ending = new CompletableFuture<BoundedTask<Void>>();
    var reporting = new CompletableFuture<BoundedTask<Void>>();
    var recording = new CountDownLatch(1);
    beforeTheRecord(
        video,
        () -> {
          recording.countDown();
          var end = ending.join();
          await().atMost(BOUND).until(() -> end.isDone() || end.isBlockedOnAMonitor());
        });
    afterStop.set(stopped -> {
      var other = jobs.stream().filter(job -> !job.getJobAttemptId().equals(stopped)).findFirst();
      var report =
          BoundedTask.start(() -> worker.reportStarted(startedOn(other.orElseThrow(), LIBX264)));
      reporting.complete(report);
      await().atMost(BOUND).until(() -> recording.getCount() == 0 || report.isBlockedOnAMonitor());
    });

    ending.complete(
        BoundedTask.start(() -> sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId))));

    ending.join().await(BOUND);
    assertThat(reporting).isCompleted();
    reporting.join().await(BOUND);
    assertThat(recording.getCount()).isZero();
    assertThat(jobs)
        .extracting(job -> job.getVariant().getVariantLabel())
        .noneMatch(label -> sessions.hasHardwareEncoderFailed(reg(streamSessionId), label));
  }

  // The reconnect ends the job attempt while its stop command is on the way to the worker, and
  // wakes the request that waits for a segment. The recorded failure already rules out the
  // hardware encoder, so playback has to hear of it.
  @Test
  @DisplayName(
      "Should publish the recorded hardware encoder failure once when the worker reconnects while"
          + " the server stops the job attempt")
  void shouldPublishTheRecordedFailureOnceWhenTheWorkerReconnectsWhileTheServerStopsTheJobAttempt()
      throws Exception {
    var workerId = UUID.randomUUID();
    var onStop = new AtomicReference<Consumer<Uuid>>();
    var worker =
        ReportingWorker.connect(listener, nvencWorker(workerId, 1), runningOnFirstStop(onStop));
    var dispatched = registered(h264Encode(false));
    var registration = dispatched.registration();
    assertThat(sessions.dispatch(dispatched, Optional.empty())).isPresent();
    worker.reportVideoEncoders(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());
    var requests = sessions.heldSegmentRequests();
    var reconnecting = new CompletableFuture<BoundedTask<ReportingWorker>>();

    try (var wake = requests.nextWake(registration, "720p")) {
      onStop.set(_ -> {
        assertThat(sessions.hasHardwareEncoderFailed(registration, "720p")).isTrue();
        var reconnect =
            BoundedTask.start(() -> ReportingWorker.connect(listener, nvencWorker(workerId, 1)));
        assertFires(wake);
        reconnecting.complete(reconnect);
      });
      worker.reportStarted(startedOn(dispatched.job(), LIBX264));
    }

    assertThat(reconnecting).isCompleted();
    reconnecting.join().await(BOUND);
    assertThat(sessions.hasHardwareEncoderFailed(registration, "720p")).isTrue();
    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class))
        .containsExactly(
            HardwareEncoderFailedEvent.builder()
                .registration(registration)
                .jobAttemptId(fromProto(dispatched.job().getJobAttemptId()))
                .variantLabel("720p")
                .build());
  }

  private static void assertFires(VariantWakes.Wake wake) {
    try {
      assertThat(wake.await(BOUND)).as("the reconnect wakes the request").isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted before the wake fired", interrupted);
    }
  }

  private static JobAttemptStarted startedOn(VariantJob job, WorkerVerifiedVideoEncoder encoder) {
    return JobAttemptStarted.newBuilder()
        .setJobAttemptId(job.getJobAttemptId())
        .setEncoderBackend(encoder.getBackend())
        .build();
  }

  private static WorkerRegistration nvencWorker(UUID workerId, WorkerVerifiedVideoEncoder libx264) {
    var registration = nvencWorker(workerId, 2).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .clearSoftwareVideoEncoders()
        .addSoftwareVideoEncoders(libx264);
    return registration.build();
  }

  private static WorkerVerifiedVideoEncoder libx264Verified(boolean keyframeVerified) {
    return LIBX264.toBuilder().setKeyframeVerified(keyframeVerified).build();
  }

  private static WorkerRegistration nvencWorker(UUID workerId, int slots) {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(workerId))
                .setBootId(toProto(UUID.randomUUID())))
        .setCapabilities(
            WorkerCapabilities.newBuilder()
                .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                .addVideoEncoders(H264_NVENC)
                .addSoftwareVideoEncoders(LIBX264))
        .setAvailableSlots(slots)
        .build();
  }

  private static VariantJob h264Encode(boolean softwareEncoder) {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .setDecision(
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
                .setVideo(
                    VideoDecision.newBuilder()
                        .setMode(VideoMode.VIDEO_MODE_ENCODE)
                        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264)
                        .setSoftwareEncoder(softwareEncoder)))
        .build();
  }

  private static VideoDecision observedHardwareEncode() {
    return mock(VideoDecision.class, delegatesTo(h264Encode(false).getDecision().getVideo()));
  }

  // The server reads the codec family of a running job attempt only to record its failure.
  private static void beforeTheRecord(VideoDecision video, BoundedTask.Action action) {
    when(video.getCodecFamily())
        .thenAnswer(_ -> {
          action.run();
          return VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
        });
  }

  // The server reads the label of a job attempt that starts in software first while it records the
  // failure.
  private static void onceDuringTheRecord(VariantSpec variant, Runnable action) {
    var next = new AtomicReference<>(action);
    when(variant.getVariantLabel())
        .thenAnswer(_ -> {
          Optional.ofNullable(next.getAndSet(null)).ifPresent(Runnable::run);
          return "720p";
        });
  }

  private static VariantSpec variant(String label) {
    return VariantSpec.newBuilder().setVariantLabel(label).build();
  }

  private static VariantJob encodeOf(
      UUID streamSessionId, String variantLabel, VideoDecision video) {
    var job =
        h264Encode(false).toBuilder()
            .setStreamSessionId(toProto(streamSessionId))
            .setVariant(VariantSpec.newBuilder().setVariantLabel(variantLabel));
    job.getDecisionBuilder().setVideo(video);
    return job.build();
  }

  private static JobAttemptFailed refusedAsFull(VariantJob job) {
    return JobAttemptFailed.newBuilder()
        .setJobAttemptId(job.getJobAttemptId())
        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED)
        .build();
  }

  private static JobAttemptFailed hardwareFailure(VariantJob job) {
    return JobAttemptFailed.newBuilder()
        .setJobAttemptId(job.getJobAttemptId())
        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED)
        .build();
  }

  // Runs the action as the start command reaches the worker, before the dispatch returns.
  private static StreamObserver<EstablishWorkerSessionResponse> runningOnStart(
      AtomicReference<Runnable> action) {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse value) {
        if (value.hasStartVariant()) {
          action.get().run();
        }
      }

      @Override
      public void onError(Throwable throwable) {
        throw new AssertionError("The worker should remain connected", throwable);
      }

      @Override
      public void onCompleted() {
        throw new AssertionError("The worker should remain connected");
      }
    };
  }

  // Runs the action once, as the first stop command reaches the worker.
  private static StreamObserver<EstablishWorkerSessionResponse> runningOnFirstStop(
      AtomicReference<Consumer<Uuid>> action) {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse value) {
        if (value.hasStopVariant()) {
          Optional.ofNullable(action.getAndSet(null))
              .ifPresent(first -> first.accept(value.getStopVariant().getJobAttemptId()));
        }
      }

      @Override
      public void onError(Throwable throwable) {
        // The worker records how the session ended.
      }

      @Override
      public void onCompleted() {
        // The worker records how the session ended.
      }
    };
  }

  private static StreamObserver<EstablishWorkerSessionResponse> collecting(
      List<EstablishWorkerSessionResponse> responses) {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse value) {
        responses.add(value);
      }

      @Override
      public void onError(Throwable throwable) {
        throw new AssertionError("The worker should remain connected", throwable);
      }

      @Override
      public void onCompleted() {
        throw new AssertionError("The worker should remain connected");
      }
    };
  }
}
