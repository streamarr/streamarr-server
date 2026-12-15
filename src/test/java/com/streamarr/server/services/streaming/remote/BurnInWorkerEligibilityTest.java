package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.transcode.v1.BurnedInSubtitle;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ImageSubtitleFormat;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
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
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

// ADR 0097: the server dispatches burn-in only to a worker that advertises the capability.
@Tag("UnitTest")
@DisplayName("Burn-In Worker Eligibility Tests")
class BurnInWorkerEligibilityTest {

  private static final WorkerVerifiedVideoEncoder LIBX264 =
      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264").toBuilder()
          .setKeyframeVerified(true)
          .build();
  private static final WorkerVerifiedVideoEncoder H264_NVENC =
      keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc");

  private final WorkerServices registry = LiveWorkerConnectionRegistryFixture.defaultRegistry();

  @ParameterizedTest
  @EnumSource(
      value = ImageSubtitleFormat.class,
      names = {
        "IMAGE_SUBTITLE_FORMAT_PGS",
        "IMAGE_SUBTITLE_FORMAT_VOBSUB",
        "IMAGE_SUBTITLE_FORMAT_DVB"
      })
  @DisplayName(
      "Should send a burn-in job to the worker that advertises the format when another advertises"
          + " none")
  void shouldSendABurnInJobToTheWorkerThatAdvertisesTheFormatWhenAnotherAdvertisesNone(
      ImageSubtitleFormat format) {
    var withoutBurnIn = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var withBurnIn = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(UUID.randomUUID(), worker(), collecting(withoutBurnIn));
    var burnInSessionId =
        registry.connections.register(
            UUID.randomUUID(), workerBurningIn(format), collecting(withBurnIn));
    var job = burnInJob(format);

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .containsExactly(new ExecutionTargetId(burnInSessionId.toString()));
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isOne();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    assertThat(withBurnIn).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(withoutBurnIn).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @ParameterizedTest(name = "a worker that burns in {0} gets no job that burns in {1}")
  @CsvSource({
    "IMAGE_SUBTITLE_FORMAT_PGS, IMAGE_SUBTITLE_FORMAT_VOBSUB",
    "IMAGE_SUBTITLE_FORMAT_PGS, IMAGE_SUBTITLE_FORMAT_DVB",
    "IMAGE_SUBTITLE_FORMAT_VOBSUB, IMAGE_SUBTITLE_FORMAT_PGS",
    "IMAGE_SUBTITLE_FORMAT_VOBSUB, IMAGE_SUBTITLE_FORMAT_DVB",
    "IMAGE_SUBTITLE_FORMAT_DVB, IMAGE_SUBTITLE_FORMAT_PGS",
    "IMAGE_SUBTITLE_FORMAT_DVB, IMAGE_SUBTITLE_FORMAT_VOBSUB"
  })
  @DisplayName("Should keep a burn-in job off a worker when it advertises only another format")
  void shouldKeepABurnInJobOffAWorkerWhenItAdvertisesOnlyAnotherFormat(
      ImageSubtitleFormat advertised, ImageSubtitleFormat needed) {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        UUID.randomUUID(), workerBurningIn(advertised), collecting(responses));
    var job = burnInJob(needed);

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEmpty();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isZero();
    assertThat(registry.placement.dispatch(job, Optional.empty())).isEmpty();
    assertThat(responses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName("Should send an encode to a worker without burn-in when the encode burns nothing in")
  void shouldSendAnEncodeToAWorkerWithoutBurnInWhenTheEncodeBurnsNothingIn() {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(UUID.randomUUID(), worker(), collecting(responses));

    assertThat(registry.placement.dispatch(h264Encode(), Optional.empty())).isPresent();
    assertThat(responses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 99})
  @DisplayName(
      "Should require no burn-in feature when the job names an unspecified or unknown format")
  void shouldRequireNoBurnInFeatureWhenTheJobNamesAnUnspecifiedOrUnknownFormat(int format) {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(UUID.randomUUID(), worker(), collecting(responses));
    var subtitle = BurnedInSubtitle.newBuilder().setStreamIndex(2).setFormatValue(format).build();
    var job = h264Encode().toBuilder();
    job.getDecisionBuilder().setBurnedInSubtitle(subtitle);

    assertThat(registry.placement.dispatch(job.build(), Optional.empty())).isPresent();
    assertThat(responses)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .extracting(
            response -> response.getStartVariant().getJob().getDecision().getBurnedInSubtitle())
        .containsExactly(subtitle);
  }

  // A later job attempt of a pinned variant runs where the pinned backend runs, and still only
  // where the worker burns in the track's format.
  @Test
  @DisplayName(
      "Should keep a pinned burn-in variant off the pinned encoder's worker when it advertises no"
          + " burn-in")
  void shouldKeepAPinnedBurnInVariantOffThePinnedEncodersWorkerWhenItAdvertisesNoBurnIn() {
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = burnInJob(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS);
    registry.connections.register(
        UUID.randomUUID(), worker(), collecting(new CopyOnWriteArrayList<>()));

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

  @Test
  @DisplayName(
      "Should send a pinned burn-in variant to the pinned encoder's worker when it advertises the"
          + " format")
  void shouldSendAPinnedBurnInVariantToThePinnedEncodersWorkerWhenItAdvertisesTheFormat() {
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = burnInJob(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS);
    registry.connections.register(
        UUID.randomUUID(), worker(), collecting(new CopyOnWriteArrayList<>()));
    var burnInSessionId =
        registry.connections.register(
            UUID.randomUUID(),
            workerBurningIn(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS),
            collecting(new CopyOnWriteArrayList<>()));

    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .isOne();
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.of(pinned)))
        .containsExactly(new ExecutionTargetId(burnInSessionId.toString()));
    assertThat(registry.placement.dispatch(job, Optional.of(pinned))).isPresent();
  }

  // A 10-bit encode that burns in a subtitle needs both on one worker: an encoder that writes 10
  // bits, and the track's format.
  @Test
  @DisplayName(
      "Should send a 10-bit burn-in job only to the worker that offers both when two others each"
          + " offer one")
  void shouldSendA10BitBurnInJobOnlyToTheWorkerThatOffersBothWhenTwoOthersEachOfferOne() {
    var tenBitOnly = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var burnInOnly = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var both = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var pgs = ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
    registry.connections.register(
        UUID.randomUUID(), writing10Bits(worker()), collecting(tenBitOnly));
    registry.connections.register(UUID.randomUUID(), workerBurningIn(pgs), collecting(burnInOnly));
    var job = burnInJob(pgs).toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setOutputBitDepth(10);

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isEmpty();
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isZero();
    assertThat(registry.placement.dispatch(job.build(), Optional.empty())).isEmpty();

    var bothSessionId =
        registry.connections.register(
            UUID.randomUUID(), writing10Bits(workerBurningIn(pgs)), collecting(both));
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .containsExactly(new ExecutionTargetId(bothSessionId.toString()));
    assertThat(
            registry.placement.availableSlots(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .isOne();
    assertThat(registry.placement.dispatch(job.build(), Optional.empty())).isPresent();
    assertThat(both).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(tenBitOnly).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(burnInOnly).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  // A software encode after a hardware encoder failed runs on the worker's software encoder, where
  // the worker burns in the same formats.
  @Test
  @DisplayName(
      "Should run a software burn-in job on the software encoder of the worker that advertises the"
          + " format when each worker's counted encoder is hardware")
  void shouldRunASoftwareBurnInJobOnTheSoftwareEncoderWhenEachWorkersCountedEncoderIsHardware() {
    var withoutBurnIn = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var withBurnIn = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var pgs = ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
    registry.connections.register(
        UUID.randomUUID(),
        withASoftwareEncoder(countingOn(H264_NVENC, worker())),
        collecting(withoutBurnIn));
    var burnInSessionId =
        registry.connections.register(
            UUID.randomUUID(),
            withASoftwareEncoder(countingOn(H264_NVENC, workerBurningIn(pgs))),
            collecting(withBurnIn));
    var job = burnInJob(pgs).toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true);

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, job.getDecision(), Optional.empty()))
        .containsExactly(new ExecutionTargetId(burnInSessionId.toString()));
    assertThat(registry.placement.dispatch(job.build(), Optional.empty()))
        .get()
        .isInstanceOfSatisfying(
            VariantDispatch.Encode.class,
            encode -> assertThat(encode.encoder().backend().encoder()).isEqualTo("libx264"));
    assertThat(withBurnIn)
        .filteredOn(EstablishWorkerSessionResponse::hasStartVariant)
        .extracting(response -> response.getStartVariant().getJob().getDecision())
        .containsExactly(job.getDecision());
    assertThat(withoutBurnIn).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  // The stream decision reads these encoders, and plans a burn-in only where one free encoder lists
  // the format beside every feature of the encode's output.
  @Test
  @DisplayName(
      "Should offer the decision each encoder's own features and the worker's burn-in formats"
          + " when the worker registers")
  void shouldOfferTheDecisionEachEncodersOwnFeaturesAndTheWorkersBurnInFormatsWhenItRegisters() {
    var registration =
        withASoftwareEncoder(
            writing10Bits(
                workerBurningIn(
                    ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS,
                    ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB)));
    registry.connections.register(
        UUID.randomUUID(), registration, collecting(new CopyOnWriteArrayList<>()));
    var burnsIn = Set.of(VideoEncodeFeature.BURN_IN_PGS, VideoEncodeFeature.BURN_IN_DVB);
    var hardware =
        tuple(
            "h264_nvenc",
            Set.of(
                VideoEncodeFeature.TEN_BIT,
                VideoEncodeFeature.BURN_IN_PGS,
                VideoEncodeFeature.BURN_IN_DVB));
    var software = tuple("libx264", burnsIn);

    var free = registry.placement.encoders(SOURCE_NAMESPACE_ID, FREE_NOW);
    var verified = registry.placement.encoders(SOURCE_NAMESPACE_ID, VERIFIED);
    assertThat(free.advertised())
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(hardware);
    assertThat(verified.advertised())
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(hardware);
    assertThat(free.software())
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(software);
    assertThat(verified.software())
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(software);
  }

  @Test
  @DisplayName(
      "Should send a burn-in job to a worker's new encoder when the worker reports another video"
          + " encoder")
  void shouldSendABurnInJobToAWorkersNewEncoderWhenTheWorkerReportsAnotherVideoEncoder() {
    var workerId = UUID.randomUUID();
    var vobSub = ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB;
    var sessionId =
        registry.connections.register(
            workerId, workerBurningIn(vobSub), collecting(new CopyOnWriteArrayList<>()));

    registry.placement.changeVideoEncoders(
        workerId,
        sessionId,
        VideoEncodersChanged.newBuilder().addVideoEncoders(H264_NVENC).build());

    assertThat(registry.placement.dispatch(burnInJob(vobSub), Optional.empty()))
        .get()
        .isInstanceOfSatisfying(
            VariantDispatch.Encode.class,
            encode -> {
              var encoder = encode.encoder();
              assertThat(encoder.backend().encoder()).isEqualTo("h264_nvenc");
              assertThat(encoder.encodeFeatures()).contains(VideoEncodeFeature.BURN_IN_VOBSUB);
            });
  }

  // A newer worker can list a format that this server's contract does not know.
  @ParameterizedTest
  @EnumSource(
      value = ImageSubtitleFormat.class,
      names = {
        "IMAGE_SUBTITLE_FORMAT_PGS",
        "IMAGE_SUBTITLE_FORMAT_VOBSUB",
        "IMAGE_SUBTITLE_FORMAT_DVB"
      })
  @DisplayName(
      "Should send a worker no burn-in job when it lists only the unspecified format and a format"
          + " that the contract does not know")
  void shouldSendAWorkerNoBurnInJobWhenItListsOnlyFormatsThatTheServerDoesNotName(
      ImageSubtitleFormat format) {
    var registration = worker().toBuilder();
    registration
        .getCapabilitiesBuilder()
        .addBurnInSubtitleFormats(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_UNSPECIFIED)
        .addBurnInSubtitleFormatsValue(99);
    registry.connections.register(
        UUID.randomUUID(), registration.build(), collecting(new CopyOnWriteArrayList<>()));

    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, burnInJob(format).getDecision(), Optional.empty()))
        .isEmpty();
    assertThat(registry.placement.dispatch(burnInJob(format), Optional.empty())).isEmpty();
    assertThat(registry.placement.dispatch(h264Encode(), Optional.empty())).isPresent();
  }

  // A worker that registers again states its capabilities afresh, and its new connection replaces
  // the one that still stands.
  @Test
  @DisplayName(
      "Should stop sending a worker burn-in jobs when it registers again without the format")
  void shouldStopSendingAWorkerBurnInJobsWhenItRegistersAgainWithoutTheFormat() {
    var workerId = UUID.randomUUID();
    var pgs = ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
    var firstConnection = new EndedConnection();
    var firstSessionId =
        registry.connections.register(
            workerId, identifiedAs(workerId, workerBurningIn(pgs)), firstConnection);
    var eligibleAtFirst =
        registry.placement.eligibleWorkers(
            SOURCE_NAMESPACE_ID, burnInJob(pgs).getDecision(), Optional.empty());

    var secondConnection = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.connections.register(
        workerId, identifiedAs(workerId, worker()), collecting(secondConnection));

    assertThat(eligibleAtFirst).containsExactly(new ExecutionTargetId(firstSessionId.toString()));
    assertThat(firstConnection.end).isCompletedWithValue(Status.Code.ABORTED);
    assertThat(
            registry.placement.eligibleWorkers(
                SOURCE_NAMESPACE_ID, burnInJob(pgs).getDecision(), Optional.empty()))
        .isEmpty();
    assertThat(registry.placement.dispatch(burnInJob(pgs), Optional.empty())).isEmpty();
    assertThat(registry.placement.dispatch(h264Encode(), Optional.empty())).isPresent();
    assertThat(secondConnection).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(firstConnection.responses)
        .noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  private static WorkerRegistration worker() {
    return workerBurningIn();
  }

  private static WorkerRegistration workerBurningIn(ImageSubtitleFormat... formats) {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(UUID.randomUUID()))
                .setBootId(toProto(UUID.randomUUID())))
        .setCapabilities(
            WorkerCapabilities.newBuilder()
                .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                .addVideoEncoders(LIBX264)
                .addAllBurnInSubtitleFormats(List.of(formats)))
        .setAvailableSlots(1)
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static WorkerRegistration writing10Bits(WorkerRegistration worker) {
    return countingOn(
        H264_NVENC.toBuilder()
            .addEncodeFeatures(
                com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT)
            .build(),
        worker);
  }

  private static WorkerRegistration countingOn(
      WorkerVerifiedVideoEncoder encoder, WorkerRegistration worker) {
    var registration = worker.toBuilder();
    registration.getCapabilitiesBuilder().clearVideoEncoders().addVideoEncoders(encoder);
    return registration.build();
  }

  private static WorkerRegistration identifiedAs(UUID workerId, WorkerRegistration worker) {
    var registration = worker.toBuilder();
    registration.getWorkerBuilder().setWorkerId(toProto(workerId));
    return registration.build();
  }

  private static WorkerRegistration withASoftwareEncoder(WorkerRegistration worker) {
    var registration = worker.toBuilder();
    registration.getCapabilitiesBuilder().addSoftwareVideoEncoders(LIBX264);
    return registration.build();
  }

  private static VariantJob burnInJob(ImageSubtitleFormat format) {
    var job = h264Encode().toBuilder();
    job.getDecisionBuilder()
        .setBurnedInSubtitle(BurnedInSubtitle.newBuilder().setStreamIndex(2).setFormat(format));
    return job.build();
  }

  private static VariantJob h264Encode() {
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
                        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264)))
        .build();
  }

  /** A worker's connection that remembers what the server sent and how the server ended it. */
  private static final class EndedConnection
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final List<EstablishWorkerSessionResponse> responses = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Status.Code> end = new CompletableFuture<>();

    @Override
    public void onNext(EstablishWorkerSessionResponse response) {
      responses.add(response);
    }

    @Override
    public void onError(Throwable failure) {
      end.complete(Status.fromThrowable(failure).getCode());
    }

    @Override
    public void onCompleted() {
      end.complete(Status.Code.OK);
    }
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
