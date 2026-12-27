package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.ProbedCodecFamily.AV1;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.HEVC;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ProbeFixture.hdr10HevcProbe;
import static com.streamarr.server.fixtures.ProbeFixture.hevcMain10Probe;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.hevcNvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.HardwareEncodedFamiliesAndExpectedEncode;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Encoder Choice Tests")
class StreamSessionEncoderChoiceTest {

  private static final ExecutionTargetId AV1_WORKER = new ExecutionTargetId("av1-worker");
  private static final ExecutionTargetId H264_WORKER = new ExecutionTargetId("h264-worker");
  private static final ExecutionTargetId NVENC_WORKER = new ExecutionTargetId("nvenc-worker");

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final ServerSettingsService serverSettings = rig.serverSettings();
  private final StreamSessionService service = rig.service();
  private final ProducerLifecycleService producerLifecycle = rig.producerLifecycle();
  private final AuthenticatedIdentity serverAdmin =
      AuthenticatedIdentityFixture.accountScopedBuilder().build();

  @Test
  @DisplayName(
      "Should hold a chosen encoder backend and preset for every ladder variant when only the"
          + " first-listed variant has a job attempt")
  void
      shouldHoldAChosenEncoderBackendAndPresetForEveryLadderVariantWhenOnlyTheFirstListedHasAJob() {
    useAnHevcSourceThatTheLadderEncodes();
    useWorkers(Map.entry(H264_WORKER, libx264()));

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var labels = session.getVariants().stream().map(QualityVariant::label).toList();
    assertThat(labels).hasSizeGreaterThan(1);
    assertThat(session.getVariantEncoders())
        .containsOnlyKeys(labels)
        .allSatisfy((_, chosen) ->
            assertThat(chosen).isEqualTo(new VariantEncoder(libx264(), EncoderPreset.FASTER)));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(
            TranscodeRequest::variantLabel,
            TranscodeRequest::pinnedEncoder,
            TranscodeRequest::encoderPreset)
        .containsExactly(
            labels.getFirst(), Optional.of(libx264()), Optional.of(EncoderPreset.FASTER));
  }

  @Test
  @DisplayName(
      "Should run a later variant's first job attempt on its chosen backend and preset when a"
          + " hardware worker joins and the preset setting changes after the session starts")
  void
      shouldRunALaterVariantsFirstJobAttemptOnItsChosenBackendAndPresetWhenWorkersAndSettingChange() {
    useAnHevcSourceThatTheLadderEncodes();
    useWorkers(Map.entry(H264_WORKER, libx264()));
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(h264Nvenc()));
    transcodeExecutor.setExecutionTargets(List.of(NVENC_WORKER, H264_WORKER));
    accepted(serverSettings.changeEncoderPreset(serverAdmin, "SLOWER"));

    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "1080p", "1080p/segment1.m4s");

    assertThat(transcodeExecutor.getStartedRequests().getLast())
        .extracting(
            TranscodeRequest::variantLabel,
            TranscodeRequest::pinnedEncoder,
            TranscodeRequest::encoderPreset)
        .containsExactly("1080p", Optional.of(libx264()), Optional.of(EncoderPreset.FASTER));
    assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "1080p"))
        .contains(H264_WORKER);
  }

  @Test
  @DisplayName(
      "Should choose the hardware backend for every variant when a worker with a free job slot"
          + " offers it after a software one")
  void shouldChooseTheHardwareBackendForEveryVariantWhenAFreeWorkerOffersItAfterASoftwareOne() {
    useAnHevcSourceThatTheLadderEncodes();
    useWorkers(Map.entry(H264_WORKER, libx264()), Map.entry(NVENC_WORKER, h264Nvenc()));

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariantEncoders().values())
        .extracting(VariantEncoder::encoder)
        .containsOnly(h264Nvenc());
    assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "480p"))
        .contains(NVENC_WORKER);
  }

  @Test
  @DisplayName(
      "Should choose the software backend for every variant when the hardware worker has no free"
          + " job slot")
  void shouldChooseTheSoftwareBackendForEveryVariantWhenTheHardwareWorkerHasNoFreeJobSlot() {
    useAnHevcSourceThatTheLadderEncodes();
    useWorkers(Map.entry(NVENC_WORKER, h264Nvenc()), Map.entry(H264_WORKER, libx264()));
    transcodeExecutor.limitJobSlots(NVENC_WORKER, 0);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariantEncoders().values())
        .extracting(VariantEncoder::encoder)
        .containsOnly(libx264());
    assertThat(transcodeExecutor.runningExecutionTarget(session.getRegistration(), "480p"))
        .contains(H264_WORKER);
  }

  @Test
  @DisplayName(
      "Should choose the software backend that lists 10 bits when the hardware backend of the"
          + " codec family lacks it")
  void shouldChooseTheSoftwareBackendThatListsTenBitsWhenTheHardwareBackendLacksIt() {
    var tenBit = libsvtav1().withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT));
    useWorkers(Map.entry(NVENC_WORKER, av1Nvenc()), Map.entry(AV1_WORKER, tenBit));
    probeResults.setDefaultProbe(
        hevcMain10Probe(
            new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));

    var session = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_10_BIT);
    assertThat(session.getVariantEncoders().values())
        .extracting(VariantEncoder::encoder)
        .containsOnly(tenBit);
  }

  @Test
  @DisplayName(
      "Should choose the preset that a ServerAdmin set for every variant when a stream session"
          + " starts")
  void shouldChooseThePresetThatAServerAdminSetForEveryVariantWhenAStreamSessionStarts() {
    useAnHevcSourceThatTheLadderEncodes();
    accepted(serverSettings.changeEncoderPreset(serverAdmin, "MEDIUM"));

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariantEncoders().values())
        .isNotEmpty()
        .extracting(VariantEncoder::preset)
        .containsOnly(EncoderPreset.MEDIUM);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::encoderPreset)
        .containsOnly(Optional.of(EncoderPreset.MEDIUM));
  }

  // ADR 0098: Automatic runs libx264 at faster, libx265 at veryfast and libsvtav1 at fast.
  @ParameterizedTest
  @MethodSource("automaticPresets")
  @DisplayName(
      "Should choose the Automatic preset of the decision's codec family for every variant when a"
          + " stream session starts")
  void shouldChooseTheAutomaticPresetOfTheDecisionsCodecFamilyForEveryVariantWhenASessionStarts(
      AutomaticPreset automatic) {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, automatic.encoders());
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec(automatic.sourceCodec())
            .bitrate(8_000_000L)
            .build());

    var session = createSession(seedMediaFile().getId(), automatic.declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily())
        .isEqualTo(automatic.codecFamily());
    assertThat(session.getVariantEncoders().values())
        .isNotEmpty()
        .extracting(VariantEncoder::preset)
        .containsOnly(automatic.preset());
    assertThat(transcodeExecutor.getStartedRequests())
        .first()
        .extracting(TranscodeRequest::encoderPreset)
        .isEqualTo(Optional.of(automatic.preset()));
  }

  private static Stream<AutomaticPreset> automaticPresets() {
    return Stream.of(
        AutomaticPreset.builder()
            .codecFamily("h264")
            .sourceCodec("hevc")
            .declaration(declarationBuilderFor(H264).build())
            .encoders(List.of(libx264()))
            .preset(EncoderPreset.FASTER)
            .build(),
        AutomaticPreset.builder()
            .codecFamily("hevc")
            .sourceCodec("h264")
            .declaration(declarationBuilderFor(HEVC).build())
            .encoders(List.of(libx264(), libx265()))
            .preset(EncoderPreset.VERYFAST)
            .build(),
        AutomaticPreset.builder()
            .codecFamily("av1")
            .sourceCodec("hevc")
            .declaration(declarationBuilderFor(AV1).build())
            .encoders(List.of(libsvtav1()))
            .preset(EncoderPreset.FAST)
            .build());
  }

  @Builder
  private record AutomaticPreset(
      String codecFamily,
      String sourceCodec,
      ClientCapabilityDeclaration declaration,
      List<WorkerVerifiedEncoder> encoders,
      EncoderPreset preset) {

    @Override
    public String toString() {
      return codecFamily;
    }
  }

  @Test
  @DisplayName(
      "Should choose no encoder for a copy and the worker's encoder for each lower variant when"
          + " Auto copies the video")
  void shouldChooseNoEncoderForACopyAndTheWorkersEncoderForEachLowerVariantWhenAutoCopies() {
    useWorkers(Map.entry(H264_WORKER, libx264()));

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariantEncoders())
        .containsOnlyKeys("720p", "480p", "360p")
        .allSatisfy((_, chosen) ->
            assertThat(chosen).isEqualTo(new VariantEncoder(libx264(), EncoderPreset.FASTER)));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::pinnedEncoder, TranscodeRequest::encoderPreset)
        .containsExactly(Optional.empty(), Optional.empty());
  }

  @Test
  @DisplayName(
      "Should choose a busy worker's encoder for a copy's lower variants when no free worker has"
          + " one")
  void shouldChooseABusyWorkersEncoderForACopysLowerVariantsWhenNoFreeWorkerHasOne() {
    useWorkers(Map.entry(H264_WORKER, libx264()));
    transcodeExecutor.limitJobSlots(H264_WORKER, 0);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariantEncoders().values())
        .hasSize(3)
        .extracting(VariantEncoder::encoder)
        .containsOnly(libx264());
  }

  // ADR 0086: after a hardware encoder failed, every worker encodes that codec family in software
  // for the rest of the playback session, a copy's lower variants included.
  @Test
  @DisplayName(
      "Should run a copy's lower variants on the software encoder when the hardware encoder of"
          + " their codec family failed earlier in the playback session")
  void shouldRunACopysLowerVariantsInSoftwareWhenTheirHardwareEncoderFailedEarlier() {
    useWorkers(Map.entry(NVENC_WORKER, h264Nvenc()));
    transcodeExecutor.setTargetSoftwareEncoders(NVENC_WORKER, List.of(libx264()));

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .excludedHardwareEncodeCodecFamilies(Set.of("h264"))
                    .build()));
    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), "720p", "720p/segment0.m4s");

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariantEncoders().values())
        .hasSize(3)
        .extracting(VariantEncoder::encoder)
        .containsOnly(libx264());
    assertThat(transcodeExecutor.getStartedRequests().getLast())
        .satisfies(job -> {
          assertThat(job.variantLabel()).isEqualTo("720p");
          assertThat(job.pinnedEncoder()).contains(libx264());
          assertThat(job.transcodeDecision().softwareEncoder()).isTrue();
        });
  }

  @Test
  @DisplayName(
      "Should start the copy alone when the worker that would encode its lower variants loses its"
          + " encoder after the decision")
  void shouldStartTheCopyAloneWhenTheWorkerForItsLowerVariantsLosesItsEncoder() {
    useWorkers(Map.entry(H264_WORKER, libx264()));
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.runBeforeNextDecisionEncoderRead(
        () -> transcodeExecutor.setTargetEncoders(H264_WORKER, List.of()));

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().lowerVariantDecision()).isEmpty();
    assertThat(session.getVariants()).isEmpty();
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "default")).isTrue();
  }

  private void useAnHevcSourceThatTheLadderEncodes() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
  }

  // The workers in failover order, each with the one encoder that it advertises.
  @SafeVarargs
  private void useWorkers(Map.Entry<ExecutionTargetId, WorkerVerifiedEncoder>... workers) {
    for (var worker : workers) {
      transcodeExecutor.setTargetEncoders(worker.getKey(), List.of(worker.getValue()));
    }

    transcodeExecutor.setExecutionTargets(Stream.of(workers).map(Map.Entry::getKey).toList());
  }

  @Test
  @DisplayName(
      "Should encode H.264 and start no AV1 job when the client declares AV1 and no worker-verified"
          + " encoder encodes AV1")
  void shouldEncodeH264AndStartNoAv1JobWhenClientDeclaresAv1AndNoWorkerVerifiedEncoderEncodesAv1() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().framerate(OptionalDouble.of(23.976)).videoCodec("hevc").build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    var file = seedMediaFile();
    var session = createSession(file.getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .containsOnly("h264");
  }

  @Test
  @DisplayName(
      "Should encode AV1 with the whole ladder when one hardware AV1 encode slot is free and"
          + " workers that encode only H.264 have more")
  void
      shouldEncodeAv1WithTheWholeLadderWhenOneHardwareAv1EncodeSlotIsFreeAndWorkersThatEncodeOnlyH264HaveMore() {
    transcodeExecutor.setAvailableSlots(4);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 3, "av1", 1));
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(Set.of("av1"));
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(session.getVariants()).hasSize(4);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .isEqualTo("av1");
  }

  @Test
  @DisplayName(
      "Should encode H.264 when every worker that encodes the declared AV1 has no free slot")
  void shouldEncodeH264WhenEveryWorkerThatEncodesTheDeclaredAv1HasNoFreeSlot() {
    transcodeExecutor.setAvailableSlots(3);
    transcodeExecutor.setEncodeSlots(Map.of("h264", 3, "av1", 0));
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(session.getVariants()).hasSizeGreaterThan(1);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .isEqualTo("h264");
  }

  // A software AV1 encoder falls behind real time on a large source, while H.264 keeps up.
  @ParameterizedTest(name = "hardware encoders for {0}")
  @ArgumentsSource(HardwareEncodedFamiliesAndExpectedEncode.class)
  @DisplayName(
      "Should encode AV1 for a client that declares AV1 and H.264 only when a worker with a free"
          + " slot encodes AV1 in hardware")
  void
      shouldEncodeAv1ForAClientThatDeclaresAv1AndH264OnlyWhenAWorkerWithAFreeSlotEncodesAv1InHardware(
          Set<String> hardwareEncodedFamilies, String expectedCodecFamily) {
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(hardwareEncodedFamilies);
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(3840).height(2160).build());

    var session = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo(expectedCodecFamily);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().videoCodecFamily())
        .isEqualTo(expectedCodecFamily);
  }

  // libx265 costs more CPU than libx264, so only a hardware HEVC encoder moves a client that
  // declares HEVC and H.264 off H.264 (ADR 0009). The worker advertises its encoders.
  @ParameterizedTest(name = "{0}")
  @MethodSource("hevcWorkerEncodersAndExpectedEncode")
  @DisplayName(
      "Should encode HEVC for a client that declares HEVC and H.264 only when a worker advertises a"
          + " hardware HEVC encoder")
  void
      shouldEncodeHevcForAClientThatDeclaresHevcAndH264OnlyWhenAWorkerAdvertisesAHardwareHevcEncoder(
          String scenario, List<WorkerVerifiedEncoder> encoders, String expectedCodecString) {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, encoders);
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("mpeg2video").build());

    createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC, H264).build());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(
            TranscodeRequest::variantLabel,
            request -> request.videoEncodeDecision().orElseThrow().codecString())
        .containsExactly("480p", expectedCodecString);
  }

  // The first variant, 854x480 at 23.976 fps, needs H.265 level 3 and H.264 level 3.
  private static Stream<Arguments> hevcWorkerEncodersAndExpectedEncode() {
    return Stream.of(
        Arguments.of("hevc_nvenc and libx264", List.of(hevcNvenc(), libx264()), "hvc1.1.6.L90.90"),
        Arguments.of("libx265 and libx264", List.of(libx265(), libx264()), "avc1.64001E"));
  }

  @Test
  @DisplayName(
      "Should encode HEVC with libx265 when the client declares only HEVC and cannot play the"
          + " source")
  void shouldEncodeHevcWithLibx265WhenTheClientDeclaresOnlyHevcAndCannotPlayTheSource() {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(), libx265()));
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("h264").build());

    var session = createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC).build());

    assertThat(session.getTranscodeDecision().encodeCodecProfile())
        .contains(EncodeCodecProfile.HEVC_MAIN);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(
            TranscodeRequest::variantLabel,
            request -> request.videoEncodeDecision().orElseThrow().codecString())
        .containsExactly("480p", "hvc1.1.6.L90.90");
  }

  @ParameterizedTest
  @CsvSource({"h264, 60", "h264, 23.976", "av1, 60", "av1, 29.97"})
  @DisplayName(
      "Should advertise the codec string that the started encode forces when the session encodes a"
          + " ladder")
  void shouldAdvertiseTheCodecStringThatTheStartedEncodeForcesWhenTheSessionEncodesALadder(
      String videoCodecFamily, double frameRate) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").framerate(OptionalDouble.of(frameRate)).build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of(videoCodecFamily));
    var file = seedMediaFile();
    var declaration =
        declarationBuilderFor(ProbedCodecFamily.fromProbedName(videoCodecFamily)).build();

    var session = createSession(file.getId(), declaration);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "token")
            .lines()
            .toList();
    var started = transcodeExecutor.getStartedRequests().getFirst();
    var codecString = started.videoEncodeDecision().orElseThrow().codecString();

    assertThat(session.getVariants()).hasSizeGreaterThan(1);
    assertThat(
            playlist.get(
                playlist.indexOf(
                        started.variantLabel() + "/stream.m3u8?" + streamUrlQuery(session, "token"))
                    - 1))
        .contains("CODECS=\"" + codecString + ",");
  }

  // ADR 0100: a codec family whose hardware encoder failed earlier in the playback session encodes
  // on its software encoder, so the encode plans only what that encoder writes.
  @Test
  @DisplayName(
      "Should encode 8-bit SDR on the software encoder when the codec family's hardware encoder"
          + " failed earlier in the playback session and only that hardware encoder writes 10 bits")
  void shouldEncode8BitSdrOnTheSoftwareEncoderWhenOnlyTheFailedHardwareEncoderWrites10Bits() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER));
    transcodeExecutor.setTargetEncoders(
        AV1_WORKER,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(av1Nvenc().backend())
                .keyframeVerified(true)
                .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT))
                .build()));
    transcodeExecutor.setTargetSoftwareEncoders(AV1_WORKER, List.of(libsvtav1()));
    probeResults.setDefaultProbe(
        hevcMain10Probe(
            new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.SDR)))
                    .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                    .build()));

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(session.getTranscodeDecision().softwareEncoder()).isTrue();
    assertThat(session.getVariantEncoders().values())
        .isNotEmpty()
        .extracting(VariantEncoder::encoder)
        .containsOnly(libsvtav1());
    assertThat(transcodeExecutor.getStartedRequests())
        .first()
        .extracting(TranscodeRequest::pinnedEncoder)
        .isEqualTo(Optional.of(libsvtav1()));
  }

  // A worker runs a software encode only on a software encoder of its codec family (ADR 0044). The
  // failed hardware encoder, offered or withdrawn, tells nothing about what that software encoder
  // writes, so the stream session waits for one in every range the client plays (ADR 0100).
  @ParameterizedTest(name = "{0}")
  @MethodSource("clientsOfAHeldAv1FamilyWithoutASoftwareEncoder")
  @DisplayName(
      "Should refuse for lack of capacity when the codec family's hardware encoder failed earlier"
          + " in the playback session and no worker has a software encoder of the family")
  void shouldRefuseForLackOfCapacityWhenNoWorkerHasASoftwareEncoderOfTheFamilyWhoseHardwareFailed(
      List<WorkerVerifiedEncoder> av1Encoders, CompatibleBase clientBase) {
    useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder();
    transcodeExecutor.setTargetEncoders(AV1_WORKER, av1Encoders);

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(av1Declaration(List.of(clientBase)))
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // The client played the encode that the continuation continues. A worker stops offering a
  // hardware encoder that failed (ADR 0100), and it may do so before it reports the failure.
  @ParameterizedTest(name = "{0}")
  @MethodSource("av1EncodersOfAWorkerWithoutASoftwareAv1Encoder")
  @DisplayName(
      "Should refuse a software continuation for lack of capacity when no worker has a software"
          + " encoder of its codec family")
  void shouldRefuseASoftwareContinuationForLackOfCapacityWhenNoWorkerHasASoftwareEncoderOfItsFamily(
      List<WorkerVerifiedEncoder> av1Encoders) {
    useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder();
    transcodeExecutor.setTargetEncoders(AV1_WORKER, av1Encoders);

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.SDR)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareContinuation(
                    Optional.of(new SoftwareContinuation("av1", EncodeFormat.SDR_8_BIT)))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private static Stream<Arguments> clientsOfAHeldAv1FamilyWithoutASoftwareEncoder() {
    return Stream.of(CompatibleBase.SDR, CompatibleBase.PQ)
        .flatMap(base ->
            failedAv1EncoderOfferedOrWithdrawn()
                .map(encoders ->
                    Arguments.of(
                        Named.of(
                            "a client of AV1 in " + base + ", and " + encoders.getName(),
                            encoders.getPayload()),
                        base)));
  }

  private static Stream<Arguments> av1EncodersOfAWorkerWithoutASoftwareAv1Encoder() {
    return failedAv1EncoderOfferedOrWithdrawn().map(Arguments::of);
  }

  private static Stream<Named<List<WorkerVerifiedEncoder>>> failedAv1EncoderOfferedOrWithdrawn() {
    return Stream.of(
        Named.of("the worker still offers the failed hardware encoder", List.of(av1Nvenc())),
        Named.of("the worker withdrew the failed hardware encoder", List.of()));
  }

  // The history's failed formats still bind a codec family that waits for a software encoder, so a
  // client that plays it only in a failed range has nothing to wait for.
  @Test
  @DisplayName(
      "Should refuse for no eligible video format when no worker has a software encoder of the held"
          + " codec family and the only range the client plays failed earlier")
  void shouldRefuseForNoEligibleVideoFormatWhenTheOnlyRangeTheClientPlaysFailedEarlier() {
    useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder();
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.PQ)))
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .excludedEncodeFormats(Set.of(EncodeFormat.hdr(VideoRange.PQ)))
                .build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isZero();
  }

  // The worker's hardware AV1 encoder lists no encode feature, and the worker has no software AV1
  // encoder. The source is HDR10 HEVC.
  private void useAnHdr10SourceAndAnAv1WorkerWithoutASoftwareEncoder() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of(av1Nvenc()));
    probeResults.setDefaultProbe(hdr10HevcProbe());
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return rig.createSession(mediaFileId, declaration);
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }
}
