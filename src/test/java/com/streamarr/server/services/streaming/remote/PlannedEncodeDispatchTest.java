package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.services.streaming.remote.Av1EncodeCase.DOLBY_VISION_TO_PQ;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.softwareEncoderAskedFor;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.svtAv1Encoder;
import static com.streamarr.server.services.streaming.remote.RegisteredJobs.registered;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
import static com.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ;
import static com.streamarr.transcode.v1.VideoEncodeFeature.VIDEO_ENCODE_FEATURE_PQ;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.remote.variant.PlannedVariantJobFixture;
import com.streamarr.transcode.v1.BurnedInSubtitle;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ImageSubtitleFormat;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoEncodeFeature;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.VideoMode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Planned Encode Dispatch Tests")
class PlannedEncodeDispatchTest {
  @RequiredArgsConstructor
  private enum Pgs {
    CLIENT_LAYER(List.of(SubtitleLayerFormat.PGS), List.of()),
    BURN_IN(List.of(), List.of(IMAGE_SUBTITLE_FORMAT_PGS));

    private final List<SubtitleLayerFormat> layer;
    private final List<ImageSubtitleFormat> workerFormats;
  }

  static Stream<Av1EncodeCase> encodes() {
    return Av1EncodeCase.encodes();
  }

  static Stream<Arguments> plannedEncodes() {
    return encodes()
        .flatMap(encode -> Stream.of(Pgs.values()).map(pgs -> Arguments.of(encode, pgs)));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("plannedEncodes")
  @DisplayName("Should start the planned encode when one worker offers exactly its features")
  void shouldStartThePlannedEncodeWhenOneWorkerOffersExactlyItsFeatures(
      Av1EncodeCase encode, Pgs pgs) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var worker = connect(listener, encode.features(), pgs.workerFormats);
    var job = plan(sessions, encode, pgs);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(worker.starts()).containsExactly(softwareEncoderAskedFor(job));
  }

  static Stream<Arguments> withdrawnFeatures() {
    return encodes()
        .flatMap(encode ->
            encode.features().stream()
                .flatMap(missing ->
                    Stream.of(Pgs.values()).map(pgs -> Arguments.of(encode, pgs, missing))));
  }

  @ParameterizedTest(name = "{0}, {1}, missing {2}")
  @MethodSource("withdrawnFeatures")
  @DisplayName(
      "Should plan 8-bit SDR and refuse the original job when the encoder loses a required feature")
  void shouldPlan8BitSdrAndRefuseTheOriginalJobWhenTheEncoderLosesARequiredFeature(
      Av1EncodeCase encode, Pgs pgs, VideoEncodeFeature missing) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var worker = connect(listener, encode.features(), pgs.workerFormats);
    var original = plan(sessions, encode, pgs);
    var remaining = encode.features().stream().filter(feature -> feature != missing).toList();
    var changed =
        VideoEncodersChanged.newBuilder().addVideoEncoders(svtAv1Encoder(remaining)).build();

    worker.session().reportVideoEncoders(changed);

    assertThat(sessions.dispatch(registered(original), Optional.empty())).isEmpty();
    assertThat(worker.starts()).isEmpty();
    var alternative = plan(sessions, encode.as8BitSdr(), pgs);
    assertThat(sessions.dispatch(registered(alternative), Optional.empty())).isPresent();
    assertThat(worker.starts()).containsExactly(softwareEncoderAskedFor(alternative));
  }

  @ParameterizedTest
  @MethodSource("encodes")
  @DisplayName(
      "Should refuse the selected PGS track when the remaining worker burns in only VobSub")
  void shouldRefuseTheSelectedPgsTrackWhenTheRemainingWorkerBurnsInOnlyVobSub(
      Av1EncodeCase encode) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var originalWorker = connect(listener, encode.features(), Pgs.BURN_IN.workerFormats);
    var other = connect(listener, encode.features(), List.of(IMAGE_SUBTITLE_FORMAT_VOBSUB));
    var job = plan(sessions, encode, Pgs.BURN_IN);

    originalWorker.session().disconnect();

    var source = encode.source().session();
    assertThat(
            rejectionOf(
                source.plan(
                    sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).advertised(),
                    Pgs.BURN_IN.layer)))
        .isInstanceOf(CreateStreamSessionRejection.NoEligibleVideoFormat.class);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();
    assertThat(originalWorker.starts()).isEmpty();
    assertThat(other.starts()).isEmpty();
  }

  @Test
  @DisplayName("Should plan 8-bit SDR when separate workers offer PQ and Dolby Vision conversion")
  void shouldPlan8BitSdrWhenSeparateWorkersOfferPqAndDolbyVisionConversion() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    connect(listener, List.of(VIDEO_ENCODE_FEATURE_PQ), Pgs.BURN_IN.workerFormats);
    connect(listener, List.of(VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ), Pgs.BURN_IN.workerFormats);

    var job = plan(sessions, DOLBY_VISION_TO_PQ.as8BitSdr(), Pgs.BURN_IN);

    assertThat(job.getDecision().getVideo().getOutputBitDepth()).isEqualTo(8);
  }

  @Test
  @DisplayName(
      "Should start a Dolby Vision to PQ encode only on a worker offering both features when"
          + " separate workers each offer one")
  void shouldStartADolbyVisionToPqEncodeOnlyOnAWorkerOfferingBothWhenSeparateWorkersEachOfferOne() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var eligible = connect(listener, DOLBY_VISION_TO_PQ.features(), Pgs.BURN_IN.workerFormats);
    var job = plan(sessions, DOLBY_VISION_TO_PQ, Pgs.BURN_IN);
    eligible.session().disconnect();
    var pq = connect(listener, List.of(VIDEO_ENCODE_FEATURE_PQ), Pgs.BURN_IN.workerFormats);
    var conversion =
        connect(
            listener, List.of(VIDEO_ENCODE_FEATURE_DOLBY_VISION_TO_PQ), Pgs.BURN_IN.workerFormats);

    assertThat(sessions.dispatch(registered(job), Optional.empty())).isEmpty();

    var replacement = connect(listener, DOLBY_VISION_TO_PQ.features(), Pgs.BURN_IN.workerFormats);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(replacement.starts()).containsExactly(softwareEncoderAskedFor(job));
    assertThat(eligible.starts()).isEmpty();
    assertThat(pq.starts()).isEmpty();
    assertThat(conversion.starts()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start on another eligible worker when a competing encode takes the last slot")
  void shouldStartOnAnotherEligibleWorkerWhenACompetingEncodeTakesTheLastSlot() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var busy = connect(listener, DOLBY_VISION_TO_PQ.features(), Pgs.BURN_IN.workerFormats);
    var free = connect(listener, DOLBY_VISION_TO_PQ.features(), Pgs.BURN_IN.workerFormats);
    var job = plan(sessions, DOLBY_VISION_TO_PQ, Pgs.BURN_IN);
    var competing = plan(sessions, Av1EncodeCase.SDR_8_BIT, Pgs.CLIENT_LAYER);
    var target = busy.session().executionTarget();
    assertThat(sessions.dispatchTo(target, registered(competing), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);

    assertThat(sessions.dispatchTo(target, registered(job), Optional.empty()))
        .isEqualTo(new JobDispatch.Refused(StartRefusal.NO_FREE_JOB_SLOT));
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(busy.starts()).containsExactly(softwareEncoderAskedFor(competing));
    assertThat(free.starts()).containsExactly(softwareEncoderAskedFor(job));
  }

  private static VariantJob plan(WorkerSessions sessions, Av1EncodeCase encode, Pgs pgs) {
    var source = encode.source().session();
    var request =
        accepted(
            source.plan(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).advertised(), pgs.layer));
    var expected = encode.output();
    var decision = request.transcodeDecision();
    assertThat(decision.burnedInSubtitle().isPresent()).isEqualTo(pgs == Pgs.BURN_IN);
    assertThat(decision.plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.Encode.class,
            output -> {
              assertThat(output.bitDepth()).isEqualTo(expected.bitDepth);
              assertThat(output.dynamicRange().compatibleBase()).isEqualTo(expected.base);
            });

    var job = PlannedVariantJobFixture.jobFor(request);
    var video = job.getDecision().getVideo();
    assertThat(video.getMode()).isEqualTo(VideoMode.VIDEO_MODE_ENCODE);
    assertThat(video.getCodecFamily()).isEqualTo(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1);
    assertThat(video.getSourceDynamicRange().getCompatibleBase())
        .isEqualTo(encode.source().wireBase);
    assertThat(video.getOutputDynamicRange().getCompatibleBase()).isEqualTo(expected.wireBase);
    assertThat(video.getOutputBitDepth()).isEqualTo(expected.bitDepth);
    assertThat(job.getDecision().hasBurnedInSubtitle()).isEqualTo(pgs == Pgs.BURN_IN);
    if (pgs == Pgs.BURN_IN) {
      assertThat(job.getDecision().getBurnedInSubtitle())
          .isEqualTo(
              BurnedInSubtitle.newBuilder()
                  .setStreamIndex(2)
                  .setFormat(IMAGE_SUBTITLE_FORMAT_PGS)
                  .build());
    }

    return job;
  }

  private record Worker(ReportingWorker session, List<EstablishWorkerSessionResponse> responses) {
    List<VariantJob> starts() {
      return responses.stream()
          .filter(EstablishWorkerSessionResponse::hasStartVariant)
          .map(response -> response.getStartVariant().getJob())
          .toList();
    }
  }

  private static Worker connect(
      InProcessListener listener,
      List<VideoEncodeFeature> features,
      List<ImageSubtitleFormat> burnInFormats) {
    var id = UUID.randomUUID();
    var worker = registration(id, svtAv1Encoder(features)).toBuilder();
    worker.getCapabilitiesBuilder().addAllBurnInSubtitleFormats(burnInFormats);
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var session = ReportingWorker.connect(listener, worker.build(), collecting(responses));
    return new Worker(session, responses);
  }
}
