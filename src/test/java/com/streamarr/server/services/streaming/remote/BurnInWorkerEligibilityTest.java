package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.server.services.streaming.ExecutionTargetId;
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
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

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

  private final LiveWorkerConnectionRegistry registry =
      LiveWorkerConnectionRegistryFixture.defaultRegistry();

  @ParameterizedTest
  @EnumSource(
      value = ImageSubtitleFormat.class,
      names = {
        "IMAGE_SUBTITLE_FORMAT_PGS",
        "IMAGE_SUBTITLE_FORMAT_VOBSUB",
        "IMAGE_SUBTITLE_FORMAT_DVB"
      })
  @DisplayName(
      "Should send a burn-in job to the worker that advertises the track's format when another"
          + " worker with the same encoder advertises no burn-in")
  void shouldSendABurnInJobToTheWorkerThatAdvertisesTheTracksFormat(ImageSubtitleFormat format) {
    var withoutBurnIn = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var withBurnIn = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.register(UUID.randomUUID(), worker(), collecting(withoutBurnIn));
    var burnInSessionId =
        registry.register(UUID.randomUUID(), workerBurningIn(format), collecting(withBurnIn));
    var job = burnInJob(format);

    assertThat(registry.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision()))
        .containsExactly(new ExecutionTargetId(burnInSessionId.toString()));
    assertThat(registry.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision())).isOne();
    assertThat(registry.dispatch(job)).isPresent();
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
    registry.register(UUID.randomUUID(), workerBurningIn(advertised), collecting(responses));
    var job = burnInJob(needed);

    assertThat(registry.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision())).isEmpty();
    assertThat(registry.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision())).isZero();
    assertThat(registry.dispatch(job)).isEmpty();
    assertThat(responses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  @Test
  @DisplayName("Should send an encode that burns nothing in to a worker that advertises no burn-in")
  void shouldSendAnEncodeThatBurnsNothingInToAWorkerThatAdvertisesNoBurnIn() {
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    registry.register(UUID.randomUUID(), worker(), collecting(responses));

    assertThat(registry.dispatch(h264Encode())).isPresent();
    assertThat(responses).anyMatch(EstablishWorkerSessionResponse::hasStartVariant);
  }

  // A later job attempt of a pinned variant runs where the pinned backend runs, and still only
  // where the worker burns in the track's format.
  @Test
  @DisplayName(
      "Should keep a pinned burn-in variant off a worker that runs the pinned encoder when the"
          + " worker advertises no burn-in")
  void shouldKeepAPinnedBurnInVariantOffAWorkerThatRunsThePinnedEncoderWithoutBurnIn() {
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = burnInJob(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS);
    registry.register(UUID.randomUUID(), worker(), collecting(new CopyOnWriteArrayList<>()));

    assertThat(registry.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), pinned)).isZero();
    assertThat(registry.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), pinned)).isEmpty();
    assertThat(registry.dispatch(job, pinned)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should restart a pinned burn-in variant on the worker that runs the pinned encoder and"
          + " advertises the track's format")
  void shouldRestartAPinnedBurnInVariantOnTheWorkerThatAdvertisesTheTracksFormat() {
    var pinned = WorkerVerifiedEncoderFixture.libx264();
    var job = burnInJob(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS);
    registry.register(UUID.randomUUID(), worker(), collecting(new CopyOnWriteArrayList<>()));
    var burnInSessionId =
        registry.register(
            UUID.randomUUID(),
            workerBurningIn(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS),
            collecting(new CopyOnWriteArrayList<>()));

    assertThat(registry.availableSlots(SOURCE_NAMESPACE_ID, job.getDecision(), pinned)).isOne();
    assertThat(registry.eligibleWorkers(SOURCE_NAMESPACE_ID, job.getDecision(), pinned))
        .containsExactly(new ExecutionTargetId(burnInSessionId.toString()));
    assertThat(registry.dispatch(job, pinned)).isPresent();
  }

  // The stream decision plans a burn-in only where an encoder of a worker with a free slot lists
  // the format, so each encoder of the worker lists what the worker burns in.
  @Test
  @DisplayName(
      "Should list the formats that a worker burns in among the encode features of each of its"
          + " encoders")
  void shouldListTheFormatsThatAWorkerBurnsInAmongTheEncodeFeaturesOfEachOfItsEncoders() {
    var registration =
        workerBurningIn(
            ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS,
            ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB)
            .toBuilder();
    registration.getCapabilitiesBuilder().clearVideoEncoders().addVideoEncoders(H264_NVENC);
    registration.getCapabilitiesBuilder().addSoftwareVideoEncoders(LIBX264);
    registry.register(
        UUID.randomUUID(), registration.build(), collecting(new CopyOnWriteArrayList<>()));
    var burnsIn = Set.of(VideoEncodeFeature.BURN_IN_PGS, VideoEncodeFeature.BURN_IN_DVB);

    assertThat(registry.encodableVideoEncoders(SOURCE_NAMESPACE_ID))
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(tuple("h264_nvenc", burnsIn));
    assertThat(registry.encodableSoftwareVideoEncoders(SOURCE_NAMESPACE_ID))
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(tuple("libx264", burnsIn));
  }

  @Test
  @DisplayName(
      "Should keep sending burn-in jobs to a worker when it reports its video encoders again")
  void shouldKeepSendingBurnInJobsToAWorkerWhenItReportsItsVideoEncodersAgain() {
    var workerId = UUID.randomUUID();
    var registration = workerBurningIn(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB);
    var sessionId =
        registry.register(workerId, registration, collecting(new CopyOnWriteArrayList<>()));

    registry.changeVideoEncoders(
        workerId, sessionId, VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264).build());

    assertThat(registry.dispatch(burnInJob(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB)))
        .isPresent();
  }

  // A newer worker can list a format that this server's contract does not know.
  @Test
  @DisplayName(
      "Should read no burn-in from a worker when it lists the unspecified format and a format"
          + " that the contract does not know")
  void shouldReadNoBurnInFromAWorkerWhenItListsFormatsThatTheServerDoesNotName() {
    var registration = worker().toBuilder();
    registration
        .getCapabilitiesBuilder()
        .addBurnInSubtitleFormats(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_UNSPECIFIED)
        .addBurnInSubtitleFormatsValue(99);
    registry.register(
        UUID.randomUUID(), registration.build(), collecting(new CopyOnWriteArrayList<>()));

    assertThat(registry.encodableVideoEncoders(SOURCE_NAMESPACE_ID))
        .extracting(WorkerVerifiedEncoder::encodeFeatures)
        .containsExactly(Set.of());
    assertThat(registry.dispatch(h264Encode())).isPresent();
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
