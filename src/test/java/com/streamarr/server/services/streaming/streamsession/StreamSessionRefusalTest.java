package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.AV1;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcMain10OnlyDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.encodedSourceProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Refusal Tests")
class StreamSessionRefusalTest {

  private static final String MISSING_ENCODER_SESSIONS_METRIC =
      "streamarr.streaming.missing_encoder_sessions";

  private StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final SimpleMeterRegistry meters = rig.meters();
  private StreamSessionService service = rig.service();

  @ParameterizedTest
  @CsvSource({"h264", "hevc"})
  @DisplayName("Should report transient capacity when no worker can access the source")
  void shouldReportTransientCapacityWhenNoWorkerCanAccessTheSource(String videoCodec) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec(videoCodec).build());
    transcodeExecutor.setHealthy(false);
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setAvailableSlots(0);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(missingEncoderSessions()).isZero();
  }

  @Test
  @DisplayName("Should reject an encode when a connected worker has no verified video encoder")
  void shouldRejectAnEncodeWhenAConnectedWorkerHasNoVerifiedVideoEncoder() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    transcodeExecutor.setHealthy(true);
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setAvailableSlots(1);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should count one copy refusal when every video encoder is busy")
  void shouldCountOneCopyRefusalWhenEveryVideoEncoderIsBusy() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build());
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(meters.get("streamarr.streaming.stream_copy_refusals").counter().count())
        .isEqualTo(1.0);
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"0", "1"})
  @DisplayName("Should reject a stream session when no video format is eligible")
  void shouldRejectAStreamSessionWhenNoVideoFormatIsEligible(int availableSlots) {
    transcodeExecutor.setAvailableSlots(availableSlots);
    var file = seedMediaFile();
    var command =
        createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
            .capabilityDeclaration(directPlayOnlyHevcDeclaration())
            .build();

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("missingEncoderCases")
  @DisplayName(
      "Should count the missing encoder of the codec family the server would encode when no connected worker has one")
  void shouldCountTheMissingEncoderOfTheCodecFamilyTheServerWouldEncodeWhenNoConnectedWorkerHasOne(
      MissingEncoderCase missingEncoder) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    connectWorkerEncoding(missingEncoder.workerCodecFamilies());

    var outcome =
        service.createSession(
            createCommandDeclaring(
                declarationBuilderFor(
                        missingEncoder.acceptedCodecFamilies().toArray(ProbedCodecFamily[]::new))
                    .build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions(missingEncoder.expectedCodecFamily())).isOne();
    assertThat(missingEncoderSessions()).isOne();
  }

  // Without a hardware encoder the server prefers H.264 (ADR 0009).
  private static Stream<MissingEncoderCase> missingEncoderCases() {
    return Stream.of(
        MissingEncoderCase.builder()
            .name("H.264 accepted, worker encodes AV1 alone")
            .acceptedCodecFamilies(List.of(H264))
            .workerCodecFamilies(Set.of("av1"))
            .expectedCodecFamily("h264")
            .build(),
        MissingEncoderCase.builder()
            .name("AV1 accepted, worker encodes H.264 alone")
            .acceptedCodecFamilies(List.of(AV1))
            .workerCodecFamilies(Set.of("h264"))
            .expectedCodecFamily("av1")
            .build(),
        MissingEncoderCase.builder()
            .name("AV1 and H.264 accepted, worker encodes nothing")
            .acceptedCodecFamilies(List.of(AV1, H264))
            .workerCodecFamilies(Set.of())
            .expectedCodecFamily("h264")
            .build(),
        MissingEncoderCase.builder()
            .name("AV1 and H.264 accepted, worker encodes HEVC alone")
            .acceptedCodecFamilies(List.of(AV1, H264))
            .workerCodecFamilies(Set.of("hevc"))
            .expectedCodecFamily("h264")
            .build());
  }

  @Builder
  private record MissingEncoderCase(
      String name,
      List<ProbedCodecFamily> acceptedCodecFamilies,
      Set<String> workerCodecFamilies,
      String expectedCodecFamily) {

    @Override
    public String toString() {
      return name;
    }
  }

  // A worker with a busy H.264 encoder connects right after the stream session reads the connected
  // workers. That read refused the stream session for the missing encoder, so the count follows it.
  @Test
  @DisplayName(
      "Should count the missing encoder that refused the stream session when a worker with that"
          + " encoder connects right after the workers are read")
  void
      shouldCountTheMissingEncoderThatRefusedTheStreamSessionWhenAWorkerWithThatEncoderConnectsRightAfterTheWorkersAreRead() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {},
        () ->
            transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(
                List.of(connectedWorker(Set.of()), connectedWorker(Set.of("h264")))));

    var outcome =
        service.createSession(createCommandDeclaring(declarationBuilderFor(H264).build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions("h264")).isOne();
    assertThat(missingEncoderSessions()).isOne();
  }

  @Test
  @DisplayName(
      "Should refuse for a missing worker without counting a missing encoder when the read lists no"
          + " connected worker")
  void
      shouldRefuseForAMissingWorkerWithoutCountingAMissingEncoderWhenTheReadListsNoConnectedWorker() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    // The connectivity check still sees the worker, which left before the workers were read.
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(List.of());

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(missingEncoderSessions()).isZero();
  }

  @Test
  @DisplayName("Should not count a missing encoder when the worker's accepted encoder is busy")
  void shouldNotCountAMissingEncoderWhenTheWorkersAcceptedEncoderIsBusy() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(
        List.of(connectedWorker(Set.of("h264"))));

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(missingEncoderSessions()).isZero();
  }

  @Test
  @DisplayName(
      "Should not count a missing encoder when the declaration accepts no codec family that the server encodes")
  void shouldNotCountAMissingEncoderWhenTheDeclarationAcceptsNoCodecFamilyThatTheServerEncodes() {
    connectWorkerEncoding(Set.of());

    var outcome = service.createSession(createCommandDeclaring(directPlayOnlyHevcDeclaration()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions()).isZero();
  }

  // The read saw the worker's busy H.264 encoder. The worker's connection then flaps while the
  // server refuses the stream session: each connectivity check after the read answers the
  // opposite of the one before it, starting connected.
  @Test
  @DisplayName(
      "Should refuse for a busy encoder without counting a missing encoder when the worker's"
          + " connection flaps during the refusal")
  void
      shouldRefuseForABusyEncoderWithoutCountingAMissingEncoderWhenTheWorkersConnectionFlapsDuringTheRefusal() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("vp9").build());
    var executor = new WorkerWithAFlappingConnection();
    executor.setEncodeSlots(Map.of("h264", 0));
    var flappingService = serviceWith(executor, runtimeRegistry);

    var outcome =
        flappingService.createSession(createCommandDeclaring(declarationBuilderFor(H264).build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(missingEncoderSessions()).isZero();
  }

  private static final class WorkerWithAFlappingConnection extends FakeTranscodeExecutor {

    private final AtomicBoolean read = new AtomicBoolean();
    private final AtomicBoolean connected = new AtomicBoolean(true);

    @Override
    public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
      read.set(true);
      return super.verifiedVideoCodecFamiliesByWorker();
    }

    @Override
    public boolean isHealthy() {
      if (!read.get()) {
        return super.isHealthy();
      }

      return connected.getAndSet(!connected.get());
    }
  }

  @Test
  @DisplayName(
      "Should not count a missing encoder when the encode it would run has no probed frame rate")
  void shouldNotCountAMissingEncoderWhenTheEncodeItWouldRunHasNoProbedFrameRate() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("vp9").framerate(OptionalDouble.empty()).build());
    connectWorkerEncoding(Set.of());

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(missingEncoderSessions()).isZero();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesThatNeedAFrameRate")
  @DisplayName(
      "Should reject the stream session when the video must be encoded and the probe has no frame"
          + " rate")
  void shouldRejectTheStreamSessionWhenTheVideoMustBeEncodedAndTheProbeHasNoFrameRate(
      EncodeCase encode) {
    var probe = defaultProbeBuilder().videoCodec("hevc").audioCodec(encode.audioCodec());
    var options = StreamingOptions.builder().quality(encode.quality()).build();
    var file = seedMediaFile();
    var profileId = UUID.randomUUID();
    probeResults.setDefaultProbe(probe.framerate(OptionalDouble.of(23.976)).build());
    var encoded = createSession(file.getId(), profileId, options);
    service.endStreamSession(encoded.getRegistration());
    var startedRequests = List.copyOf(transcodeExecutor.getStartedRequests());
    probeResults.setDefaultProbe(probe.framerate(OptionalDouble.empty()).build());

    var outcome =
        service.createSession(createStreamSessionCommand(file.getId(), profileId, options));

    assertThat(encoded.getTranscodeDecision().transcodeMode()).isEqualTo(encode.encodingMode());
    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEqualTo(startedRequests);
  }

  private static Stream<EncodeCase> encodesThatNeedAFrameRate() {
    return Stream.of(
        EncodeCase.builder()
            .audioCodec("aac")
            .quality(VideoQuality.AUTO)
            .encodingMode(TranscodeMode.VIDEO_TRANSCODE)
            .build(),
        EncodeCase.builder()
            .audioCodec("flac")
            .quality(VideoQuality.HIGH_720P)
            .encodingMode(TranscodeMode.FULL_TRANSCODE)
            .build());
  }

  @Builder
  private record EncodeCase(String audioCodec, VideoQuality quality, TranscodeMode encodingMode) {}

  @Test
  @DisplayName(
      "Should refuse an encode for its unknown frame rate when the probe outcome names no output"
          + " frame rate")
  void shouldRefuseAnEncodeForItsUnknownFrameRateWhenTheProbeOutcomeNamesNoOutputFrameRate() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").videoPlaybackFacts(Optional.empty()).build());
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "HIGH_720P"})
  @DisplayName(
      "Should refuse an encode for its unknown frame rate before sizing a variant when the picture"
          + " is also too short to encode")
  void
      shouldRefuseAnEncodeForItsUnknownFrameRateBeforeSizingAVariantWhenThePictureIsAlsoTooShortToEncode(
          VideoQuality quality) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .height(1)
            .framerate(OptionalDouble.empty())
            .build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // No worker can change what the probe found, so the answer names the source and counts no missing
  // worker.
  @Test
  @DisplayName(
      "Should refuse the picture size without counting a missing worker when the picture has no area"
          + " and no worker is connected")
  void shouldRefuseThePictureSizeWhenThePictureHasNoAreaAndNoWorkerIsConnected() {
    probeResults.setDefaultProbe(defaultProbeBuilder().width(0).height(0).build());
    transcodeExecutor.setHealthy(false);

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(capacityRefusals("no_connected_worker")).isZero();
  }

  @Test
  @DisplayName(
      "Should refuse for missing media segments when the source has neither a duration nor a"
          + " picture area")
  void shouldRefuseForMissingMediaSegmentsWhenTheSourceHasNeitherADurationNorAPictureArea() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().duration(Duration.ZERO).width(0).height(0).build());

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoMediaSegments()));
  }

  // An encode codec counts by its codec profile alone when the worker encodes no picture of the
  // source, so a client that lists no encode codec profile has no encode at all.
  @Test
  @DisplayName(
      "Should reject the session as having no eligible format when no entry lists an encode codec"
          + " profile and the worker encodes no picture of the source")
  void
      shouldRejectTheSessionAsHavingNoEligibleFormatWhenNoEntryListsAnEncodeCodecProfileAndTheWorkerEncodesNoPictureOfTheSource() {
    probeResults.setDefaultProbe(defaultProbeBuilder().width(1).height(3).build());

    var outcome =
        service.createSession(createCommandDeclaring(hevcMain10OnlyDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report the unknown frame rate when the video must be encoded and no transcode slot is"
          + " free")
  void shouldReportTheUnknownFrameRateWhenTheVideoMustBeEncodedAndNoTranscodeSlotIsFree() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").framerate(OptionalDouble.empty()).build());
    transcodeExecutor.setAvailableSlots(0);
    var file = seedMediaFile();

    assertThat(
            service.createSession(
                createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions())))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
  }

  private double missingEncoderSessions(String codecFamily) {
    return meters
        .find(MISSING_ENCODER_SESSIONS_METRIC)
        .tag("codec_family", codecFamily)
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private double missingEncoderSessions() {
    return meters.find(MISSING_ENCODER_SESSIONS_METRIC).counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private static WorkerVerifiedCodecFamilies connectedWorker(Set<String> codecFamilies) {
    return WorkerVerifiedCodecFamilies.builder()
        .workerId(UUID.randomUUID())
        .codecFamilies(codecFamilies)
        .build();
  }

  // One connected worker that encodes exactly these codec families, with free slots for each.
  private void connectWorkerEncoding(Set<String> codecFamilies) {
    transcodeExecutor.setEncodableVideoCodecFamilies(codecFamilies);
    transcodeExecutor.setVerifiedVideoCodecFamiliesByWorker(
        List.of(connectedWorker(codecFamilies)));
  }

  // An HEVC entry that applies only to direct play, so no HLS copy or encode fits it.
  private static ClientCapabilityDeclaration directPlayOnlyHevcDeclaration() {
    return defaultDeclarationBuilder()
        .video(List.of(hevcEntryBuilder().hls(false).build()))
        .build();
  }

  @ParameterizedTest(name = "encodable {0}")
  @CsvSource(
      delimiter = '|',
      value = {"h264", "h264,hevc"})
  @DisplayName("Should reject the session when no worker encoder supports the client's only codec")
  void shouldRejectTheSessionWhenNoWorkerEncoderSupportsTheClientsOnlyCodec(
      String encodableFamilies) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    transcodeExecutor.setEncodableVideoCodecFamilies(
        Stream.of(encodableFamilies.split(",")).collect(Collectors.toSet()));
    var file = seedMediaFile();
    var command =
        createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
            .options(StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build())
            .capabilityDeclaration(declarationBuilderFor(AV1).build())
            .build();

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should reject the session for lack of capacity when only workers that cannot encode H.264"
          + " have free slots")
  void shouldRejectTheSessionForLackOfCapacityWhenOnlyWorkersThatCannotEncodeH264HaveFreeSlots() {
    transcodeExecutor.setAvailableSlots(2);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0, "av1", 2));
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var outcome =
        service.createSession(createStreamSessionCommand(file.getId(), UUID.randomUUID(), options));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
  }

  @Test
  @DisplayName(
      "Should reject the session as having no eligible format when a busy encoder's family fits no"
          + " entry")
  void shouldRejectTheSessionAsHavingNoEligibleFormatWhenABusyEncodersFamilyFitsNoEntry() {
    transcodeExecutor.setAvailableSlots(2);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().compatibleBases(List.of(CompatibleBase.PQ)).build()))
            .build();

    var outcome = service.createSession(createCommandDeclaring(declaration));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // Several server instances send encodes to the same workers, so only a worker counts them.
  @Test
  @DisplayName(
      "Should start every stream session that encodes the video when the workers have free slots"
          + " for each")
  void shouldStartEveryStreamSessionThatEncodesTheVideoWhenTheWorkersHaveFreeSlotsForEach() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    var options = StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build();

    var sessions =
        IntStream.range(0, 9)
            .mapToObj(_ -> createSession(seedMediaFile().getId(), UUID.randomUUID(), options))
            .toList();

    assertThat(sessions)
        .hasSize(9)
        .allSatisfy(session ->
            assertThat(
                    transcodeExecutor.isRunning(
                        session.getRegistration(), StreamSession.defaultVariant()))
                .isTrue());
  }

  @Test
  @DisplayName("Should start a remux when every worker slot holds an encode")
  void shouldStartARemuxWhenEveryWorkerSlotHoldsAnEncode() {
    transcodeExecutor.limitJobSlots(1);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    createSession(
        seedMediaFile().getId(),
        UUID.randomUUID(),
        StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build());
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).build());

    var remux = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(remux.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.isRunning(remux.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName("Should reject remux session creation when no worker can run the copy")
  void shouldRejectRemuxSessionCreationWhenNoWorkerCanRunTheCopy() {
    var file = seedMediaFile();
    transcodeExecutor.setExecutionTargets(List.of());
    var command =
        CreateStreamSessionCommand.builder()
            .playbackSessionId(UUID.randomUUID())
            .registration(StreamSessionRegistration.forNewStreamSession())
            .mediaFileId(file.getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(StreamingOptions.builder().build())
            .capabilityDeclaration(defaultDeclarationBuilder().build())
            .networkRoute(NetworkRoute.INTERNET)
            .build();

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getRunningCount()).isZero();
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
  }

  // The worker that could copy the video has left since the decision, and room for an encode does
  // not bring it back. The player's next try decides anew.
  @Test
  @DisplayName(
      "Should reject remux session creation without an encode when no worker can run the copy but"
          + " full workers make room")
  void shouldRejectRemuxSessionCreationWithoutAnEncodeWhenFullWorkersMakeRoom() {
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    transcodeExecutor.setExecutionTargets(List.of());

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
  }

  @Test
  @DisplayName(
      "Should count a missing worker instead of a missing slot when the only worker leaves before"
          + " a copy of the video starts")
  void shouldCountAMissingWorkerInsteadOfAMissingSlotWhenTheOnlyWorkerLeavesBeforeACopyStarts() {
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {},
        () -> {
          transcodeExecutor.setHealthy(false);
          transcodeExecutor.setExecutionTargets(List.of());
        });

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName(
      "Should count a missing worker instead of a busy encoder when the only worker leaves after"
          + " the server found room on it for an encode")
  void shouldCountAMissingWorkerInsteadOfABusyEncoderWhenTheOnlyWorkerLeavesAfterItHadRoom() {
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    transcodeExecutor.runBeforeNextDecisionEncoderRead(() -> {
      transcodeExecutor.setHealthy(false);
      transcodeExecutor.setExecutionTargets(List.of());
    });

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should reject ABR session when every worker job slot is taken")
  void shouldRejectAbrSessionWhenEveryWorkerJobSlotIsTaken() {
    transcodeExecutor.limitJobSlots(3);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());

    var singleVariantOptions =
        StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build();

    for (int i = 0; i < 3; i++) {
      var file = seedMediaFile();
      createSession(file.getId(), UUID.randomUUID(), singleVariantOptions);
    }

    var abrOptions = defaultOptions();
    var abrFile = seedMediaFile();
    var abrFileId = abrFile.getId();
    var profileId = UUID.randomUUID();

    assertThat(service.createSession(createStreamSessionCommand(abrFileId, profileId, abrOptions)))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
  }

  // The decision found a free encoder and no room for its job attempt, so the refusal names the
  // missing room and not a busy encoder.
  @Test
  @DisplayName(
      "Should count a lack of room when the last free encoder is taken while the server looks for a"
          + " free job slot")
  void shouldCountALackOfRoomWhenTheLastFreeEncoderIsTakenWhileTheServerLooksForAFreeJobSlot() {
    var executor =
        new FakeTranscodeExecutor() {
          @Override
          public int availableSlots(VariantRequirements requirements) {
            setEncodeSlots(Map.of("h264", 0));
            return super.availableSlots(requirements);
          }
        };
    executor.limitJobSlots(0);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());

    var outcome =
        serviceWith(executor, runtimeRegistry)
            .createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
  }

  // The probe does not report keyframes, so the server refuses the copy.
  @Test
  @DisplayName(
      "Should count one copy refusal when the worker with a free encoder has no room for the encode"
          + " that replaces the copy")
  void shouldCountOneCopyRefusalWhenTheWorkerWithAFreeEncoderHasNoRoomForTheEncode() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build());
    transcodeExecutor.limitJobSlots(0);
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).contains("h264");

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(meters.get("streamarr.streaming.stream_copy_refusals").counter().count()).isOne();
  }

  @Test
  @DisplayName(
      "Should refuse a stream session for lack of capacity when another start takes the last worker job slot after its admission")
  void
      shouldRefuseAStreamSessionForLackOfCapacityWhenAnotherStartTakesTheLastWorkerJobSlotAfterItsAdmission() {
    var startOnNextRegistration = new AtomicReference<Runnable>();
    runtimeRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public boolean register(StreamSession session) {
            var registered = super.register(session);
            Optional.ofNullable(startOnNextRegistration.getAndSet(null)).ifPresent(Runnable::run);
            return registered;
          }
        };
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    transcodeExecutor.limitJobSlots(1);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    var interloper =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var refused =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var interloperOutcome =
        new AtomicReference<Outcome<StreamSession, CreateStreamSessionRejection>>();
    startOnNextRegistration.set(
        () -> interloperOutcome.set(createSessionOnAnotherThread(interloper)));

    var outcome = service.createSession(refused);

    assertThat(interloperOutcome.get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(runtimeRegistry.findById(refused.registration().streamSessionId())).isEmpty();
    assertThat(transcodeExecutor.getRunningCount()).isOne();
    assertThat(capacityRefusals("no_free_worker_slot")).isOne();
  }

  // From then on, the methods that call the rig use the second service.
  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    rig = rig.toBuilder().transcodeExecutor(executor).runtimeRegistry(registry).build();
    return rig.service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private CreateStreamSessionCommand createCommandDeclaring(
      ClientCapabilityDeclaration declaration) {
    return rig.createCommandDeclaring(declaration);
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionOnAnotherThread(
      CreateStreamSessionCommand command) {
    return rig.createSessionOnAnotherThread(command);
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }
}
