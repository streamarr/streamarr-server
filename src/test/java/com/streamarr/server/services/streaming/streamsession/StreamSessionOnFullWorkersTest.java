package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.HEVC;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1Declaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.encodedSourceProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.hdr10HevcProbe;
import static com.streamarr.server.fixtures.ProbeFixture.hevcMain10Probe;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PreemptionPolicy;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand.CreateStreamSessionCommandBuilder;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session On Full Workers Tests")
class StreamSessionOnFullWorkersTest {

  private static final ExecutionTargetId AV1_WORKER = new ExecutionTargetId("av1-worker");
  private static final ExecutionTargetId H264_WORKER = new ExecutionTargetId("h264-worker");
  private static final ExecutionTargetId H264_HARDWARE_WORKER =
      new ExecutionTargetId("h264-hardware-worker");
  private static final ExecutionTargetId HEVC_WORKER = new ExecutionTargetId("hevc-worker");
  private static final ExecutionTargetId PQ_WORKER = new ExecutionTargetId("pq-worker");
  private static final ExecutionTargetId SOFTWARE_WORKER = new ExecutionTargetId("software-worker");
  private static final ExecutionTargetId RENDITION_WORKER =
      new ExecutionTargetId("rendition-worker");

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final StreamSessionService service = rig.service();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final List<ExecutionTargetId> connectedWorkers = new ArrayList<>();
  private final Set<String> encodedCodecFamilies = new HashSet<>();

  // Between two 8-bit SDR encodes that both keep up, ADR 0009 prefers the one in hardware.
  @Test
  @DisplayName(
      "Should encode AV1 in hardware when a full AV1 worker and a full H.264 worker make room")
  void shouldEncodeAv1InHardwareWhenAFullAv1WorkerAndAFullH264WorkerMakeRoom() {
    connectFull(AV1_WORKER, av1Nvenc());
    connectFull(H264_WORKER, libx264());
    transcodeExecutor.makeRoomOn(AV1_WORKER, H264_WORKER);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(workerOf(session)).contains(AV1_WORKER);
  }

  @Test
  @DisplayName(
      "Should encode AV1 in software when the full AV1 worker makes room and the full H.264 worker"
          + " has no support for that")
  void shouldEncodeAv1InSoftwareWhenTheFullH264WorkerHasNoSupportForMakingRoom() {
    connectFull(AV1_WORKER, libsvtav1());
    connectFull(H264_WORKER, libx264());
    transcodeExecutor.makeRoomOn(AV1_WORKER);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(workerOf(session)).contains(AV1_WORKER);
  }

  @Test
  @DisplayName(
      "Should encode in PQ on the full worker that writes it when a full worker without PQ makes"
          + " room too")
  void shouldEncodeInPqOnTheFullWorkerThatWritesItWhenAFullWorkerWithoutPqMakesRoomToo() {
    connectFull(AV1_WORKER, libsvtav1());
    connectFull(PQ_WORKER, writingPq(libsvtav1()));
    transcodeExecutor.makeRoomOn(AV1_WORKER, PQ_WORKER);
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        create(commandDeclaring(av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ))));

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.hdr(VideoRange.PQ));
    assertThat(workerOf(session)).contains(PQ_WORKER);
  }

  @Test
  @DisplayName(
      "Should encode AV1 in 8-bit SDR on a full worker without PQ when the full worker that writes"
          + " PQ makes no room")
  void shouldEncodeAv1In8BitSdrOnAFullWorkerWithoutPqWhenThePqWorkerMakesNoRoom() {
    connectAv1WorkersOfWhichOnlyTheOneWithoutPqMakesRoom();
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        create(commandDeclaring(av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ))));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(workerOf(session)).contains(AV1_WORKER);
  }

  // Between two 8-bit SDR encodes that both keep up, ADR 0009 prefers H.264 to software AV1.
  @Test
  @DisplayName(
      "Should encode H.264 when the full worker that writes PQ makes no room and a full H.264"
          + " worker makes room")
  void shouldEncodeH264WhenThePqWorkerMakesNoRoomAndAFullH264WorkerDoes() {
    connectAv1WorkersOfWhichOnlyTheOneWithoutPqMakesRoom();
    connectFull(H264_WORKER, libx264());
    transcodeExecutor.makeRoomOn(H264_WORKER);
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(workerOf(session)).contains(H264_WORKER);
  }

  // #58: the client declares H.265 Main 10 in PQ and H.265 Main in SDR as separate entries, and
  // its Main 10 entry stops below the source's level, so the source is encoded.
  @Test
  @DisplayName(
      "Should encode HEVC Main in 8-bit SDR on a full worker without PQ when the full worker that"
          + " writes PQ in Main 10 makes no room")
  void shouldEncodeHevcMainIn8BitSdrOnAFullWorkerWithoutPqWhenThePqWorkerMakesNoRoom() {
    connectFull(HEVC_WORKER, libx265());
    connectFull(PQ_WORKER, writingPq(libx265()));
    transcodeExecutor.makeRoomOn(HEVC_WORKER);
    transcodeExecutor.refuseRoomOn(PQ_WORKER);
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        create(
            commandDeclaring(
                declarationBuilderFor(HEVC)
                    .video(
                        List.of(
                            hevcEntryBuilder()
                                .compatibleBases(List.of(CompatibleBase.PQ))
                                .codecProfiles(upTo(VideoCodecProfile.HEVC_MAIN_10, 41))
                                .build(),
                            hevcEntryBuilder()
                                .maxBitDepth(8)
                                .codecProfiles(upTo(VideoCodecProfile.HEVC_MAIN, 51))
                                .build()))
                    .build()));

    assertThat(session.getTranscodeDecision().encodeCodecProfile())
        .contains(EncodeCodecProfile.HEVC_MAIN);
    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(workerOf(session)).contains(HEVC_WORKER);
  }

  private static List<VideoCodecProfileCapability> upTo(VideoCodecProfile profile, int level) {
    return List.of(VideoCodecProfileCapability.builder().profile(profile).maxLevel(level).build());
  }

  @Test
  @DisplayName(
      "Should ask no full worker without PQ for room when the client accepts AV1 only in PQ and the"
          + " worker that writes it makes no room")
  void shouldAskNoFullWorkerWithoutPqForRoomWhenTheClientAcceptsAv1OnlyInPq() {
    connectAv1WorkersOfWhichOnlyTheOneWithoutPqMakesRoom();
    probeResults.setDefaultProbe(hdr10HevcProbe());

    assertRefusedForLackOfCapacity(commandDeclaring(av1Declaration(List.of(CompatibleBase.PQ))));
  }

  // ADR 0100: a software continuation keeps the failed encode's range.
  @Test
  @DisplayName(
      "Should ask no full worker without PQ for room when a PQ encode continues in software and the"
          + " worker whose software encoder writes PQ makes no room")
  void shouldAskNoFullWorkerWithoutPqForRoomWhenAPqEncodeContinuesInSoftware() {
    connectAv1WorkersOfWhichOnlyTheOneWithoutPqMakesRoom();
    probeResults.setDefaultProbe(hdr10HevcProbe());

    assertRefusedForLackOfCapacity(
        commandDeclaring(av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ)))
            .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
            .softwareContinuation(
                Optional.of(new SoftwareContinuation("av1", EncodeFormat.hdr(VideoRange.PQ)))));
  }

  // ADR 0100: 8-bit SDR keeps the range of a 10-bit SDR encode.
  @Test
  @DisplayName(
      "Should continue a 10-bit SDR encode in 8-bit SDR on a full worker without 10 bits when the"
          + " worker whose software encoder writes 10 bits makes no room")
  void shouldContinueA10BitSdrEncodeIn8BitSdrWhenTheWorkerThatWrites10BitsMakesNoRoom() {
    connectAv1WorkersOfWhichOnlyTheOneWithoutPqMakesRoom();
    probeResults.setDefaultProbe(
        hevcMain10Probe(
            new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));

    var session =
        create(
            commandDeclaring(av1Declaration(List.of(CompatibleBase.SDR)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareContinuation(
                    Optional.of(new SoftwareContinuation("av1", EncodeFormat.SDR_10_BIT))));

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(session.getTranscodeDecision().softwareEncoder()).isTrue();
    assertThat(workerOf(session)).contains(AV1_WORKER);
  }

  // The hardware encoder that failed stays out, although it is the only one that writes PQ.
  @Test
  @DisplayName(
      "Should encode in 8-bit SDR with a full worker's software encoder when its hardware encoder"
          + " writes PQ but failed earlier in the playback session")
  void shouldEncodeWithAFullWorkersSoftwareEncoderWhenItsHardwareEncoderFailedEarlier() {
    connectFull(AV1_WORKER, writingPq(av1Nvenc()));
    transcodeExecutor.setTargetSoftwareEncoders(AV1_WORKER, List.of(libsvtav1()));
    transcodeExecutor.makeRoomOn(AV1_WORKER);
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        create(
            commandDeclaring(av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ)))
                .excludedHardwareEncodeCodecFamilies(Set.of("av1")));

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(session.getTranscodeDecision().softwareEncoder()).isTrue();
    assertThat(workerOf(session)).contains(AV1_WORKER);
  }

  // The free H.264 worker delivers no audio renditions (ADR 0043), so only the full worker can run
  // the session, and its hardware AV1 encoder counts again.
  @Test
  @DisplayName(
      "Should encode AV1 on a full worker when only that worker delivers the audio renditions and"
          + " the free H.264 worker delivers none")
  void shouldEncodeAv1OnAFullWorkerWhenOnlyThatWorkerDeliversTheAudioRenditions() {
    connectFull(AV1_WORKER, av1Nvenc(), libx264());
    connectFull(H264_WORKER, libx264());
    transcodeExecutor.limitJobSlots(H264_WORKER, 1);
    transcodeExecutor.makeRoomOn(AV1_WORKER);
    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(H264_WORKER);
    probeResults.setDefaultProbe(inEnglishAndFrench(encodedSourceProbeBuilder().build()));
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).containsExactly("h264");

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(workerOf(session)).contains(AV1_WORKER);
  }

  // ADR 0009 prefers H.264 to software AV1, but the H.264 worker delivers no audio renditions.
  @Test
  @DisplayName(
      "Should encode AV1 in software on the full worker that delivers the audio renditions when the"
          + " full H.264 worker delivers none")
  void shouldEncodeAv1OnTheFullWorkerThatDeliversTheAudioRenditionsWhenTheH264WorkerDoesNot() {
    connectAFullH264WorkerWithoutAudioRenditions();
    connectFull(SOFTWARE_WORKER, libsvtav1());
    transcodeExecutor.makeRoomOn(SOFTWARE_WORKER);

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(workerOf(session)).contains(SOFTWARE_WORKER);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::preemptionPolicy)
        .containsExactly(PreemptionPolicy.LEFT_VARIANT);
  }

  @Test
  @DisplayName(
      "Should refuse the stream session for lack of capacity when no full worker that makes room"
          + " delivers the audio renditions")
  void shouldRefuseForLackOfCapacityWhenNoFullWorkerThatMakesRoomDeliversTheAudioRenditions() {
    connectAFullH264WorkerWithoutAudioRenditions();
    connectFull(SOFTWARE_WORKER, libsvtav1());
    connectFull(RENDITION_WORKER, libx264());
    transcodeExecutor.makeRoomOn(SOFTWARE_WORKER);
    transcodeExecutor.refuseAudioRenditions(SOFTWARE_WORKER);

    assertRefusedForLackOfCapacity(commandDeclaring(av1AndH264Declaration()));
  }

  @Test
  @DisplayName(
      "Should ask a worker that has just connected for room when the server has ruled out the same"
          + " encoder on a worker without audio renditions")
  void shouldAskAWorkerThatHasJustConnectedForRoomWhenItsEncoderWasRuledOutOnAnotherWorker() {
    connectAFullH264WorkerWithoutAudioRenditions();
    connectFull(SOFTWARE_WORKER, libsvtav1());
    transcodeExecutor.refuseRoomOn(SOFTWARE_WORKER);
    transcodeExecutor.runBeforeNextStart(() -> {
      connectFull(RENDITION_WORKER, libx264());
      transcodeExecutor.makeRoomOn(RENDITION_WORKER);
    });

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(workerOf(session)).contains(RENDITION_WORKER);
  }

  @Test
  @DisplayName(
      "Should ask the full AV1 worker for room when neither of two full H.264 workers with"
          + " different encoders delivers the audio renditions")
  void shouldAskTheFullAv1WorkerForRoomWhenNeitherOfTwoFullH264WorkersDeliversTheAudioRenditions() {
    connectTwoFullH264WorkersWithoutAudioRenditions();
    connectFull(SOFTWARE_WORKER, libsvtav1());
    transcodeExecutor.makeRoomOn(SOFTWARE_WORKER);

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(workerOf(session)).contains(SOFTWARE_WORKER);
  }

  @Test
  @DisplayName(
      "Should ask a full worker with a ruled-out encoder for room when it connects while the server"
          + " looks for the next one")
  void shouldAskAFullWorkerWithARuledOutEncoderWhenItConnectsWhileTheServerLooksForTheNextOne() {
    connectTwoFullH264WorkersWithoutAudioRenditions();
    // The first read rules out the hardware encoder.
    transcodeExecutor.runBeforeNextDecisionEncoderRead(() ->
        transcodeExecutor.runBeforeNextDecisionEncoderRead(() -> {
          connectFull(RENDITION_WORKER, h264Nvenc());
          transcodeExecutor.makeRoomOn(RENDITION_WORKER);
        }));

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(workerOf(session)).contains(RENDITION_WORKER);
  }

  @Test
  @DisplayName(
      "Should count no capacity refusal when the next full worker takes the start that the first"
          + " one cannot run")
  void shouldCountNoCapacityRefusalWhenTheNextFullWorkerTakesTheStart() {
    connectAFullH264WorkerWithoutAudioRenditions();
    connectFull(SOFTWARE_WORKER, libsvtav1());
    transcodeExecutor.makeRoomOn(SOFTWARE_WORKER);

    create(commandDeclaring(av1AndH264Declaration()));

    assertThat(rig.capacityRefusals("no_encoder_with_free_slot")).isZero();
  }

  @Test
  @DisplayName("Should count one capacity refusal when no full worker of several can run the start")
  void shouldCountOneCapacityRefusalWhenNoFullWorkerOfSeveralCanRunTheStart() {
    connectTwoFullH264WorkersWithoutAudioRenditions();

    assertRefusedForLackOfCapacity(commandDeclaring(av1AndH264Declaration()));

    assertThat(rig.capacityRefusals("no_encoder_with_free_slot")).isOne();
  }

  private void connectTwoFullH264WorkersWithoutAudioRenditions() {
    connectAFullH264WorkerWithoutAudioRenditions();
    connectFull(H264_HARDWARE_WORKER, h264Nvenc());
    transcodeExecutor.makeRoomOn(H264_HARDWARE_WORKER);
    transcodeExecutor.refuseAudioRenditions(H264_HARDWARE_WORKER);
  }

  private void connectAFullH264WorkerWithoutAudioRenditions() {
    connectFull(H264_WORKER, libx264());
    transcodeExecutor.makeRoomOn(H264_WORKER);
    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(H264_WORKER);
    probeResults.setDefaultProbe(inEnglishAndFrench(encodedSourceProbeBuilder().build()));
  }

  private enum LastPlaceTaken {
    BEFORE_THE_FREE_PLACES_ARE_COUNTED(FakeTranscodeExecutor::runBeforeNextSlotCount),
    BEFORE_THE_ENCODER_IS_CHOSEN(FakeTranscodeExecutor::runBeforeNextDecisionEncoderRead),
    BEFORE_THE_JOB_ATTEMPT_STARTS(FakeTranscodeExecutor::runBeforeNextStart);

    private final BiConsumer<FakeTranscodeExecutor, Runnable> steer;

    LastPlaceTaken(BiConsumer<FakeTranscodeExecutor, Runnable> steer) {
      this.steer = steer;
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(LastPlaceTaken.class)
  @DisplayName(
      "Should start on the free worker when another viewer takes the last place of the preferred"
          + " worker")
  void shouldStartOnTheFreeWorkerWhenAnotherViewerTakesTheLastPlaceOfThePreferredWorker(
      LastPlaceTaken moment) {
    connectWithOnePlace(AV1_WORKER, av1Nvenc());
    connectWithOnePlace(H264_WORKER, libx264());
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    moment.steer.accept(transcodeExecutor, () -> transcodeExecutor.limitJobSlots(AV1_WORKER, 0));

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(workerOf(session)).contains(H264_WORKER);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(LastPlaceTaken.class)
  @DisplayName(
      "Should let no worker stop a left variant when another viewer takes the last place of the"
          + " preferred worker and another worker is free")
  void shouldLetNoWorkerStopALeftVariantWhenTheLastPlaceIsTakenAndAnotherWorkerIsFree(
      LastPlaceTaken moment) {
    connectWithOnePlace(AV1_WORKER, av1Nvenc());
    connectWithOnePlace(H264_WORKER, libx264());
    transcodeExecutor.makeRoomOn(AV1_WORKER, H264_WORKER);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    moment.steer.accept(transcodeExecutor, () -> transcodeExecutor.limitJobSlots(AV1_WORKER, 0));

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(workerOf(session)).contains(H264_WORKER);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::preemptionPolicy)
        .containsExactly(PreemptionPolicy.NEVER);
  }

  // Between two 8-bit SDR encodes that both keep up, ADR 0009 prefers H.264 to software AV1.
  @ParameterizedTest(name = "makes room: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should start an H.264 encode on the free worker without PQ when another viewer takes the last"
          + " place of the worker that writes PQ")
  void shouldStartAnH264EncodeOnTheFreeWorkerWhenTheLastPlaceOfThePqWorkerIsTaken(
      boolean makesRoom) {
    connectWithOnePlace(PQ_WORKER, writingPq(av1Nvenc()), libx264(), libx265());
    connectWithOnePlace(AV1_WORKER, libsvtav1(), libx264(), libx265());
    if (makesRoom) {
      transcodeExecutor.makeRoomOn(PQ_WORKER, AV1_WORKER);
    }

    probeResults.setDefaultProbe(hdr10HevcProbe());
    transcodeExecutor.runBeforeNextSlotCount(() -> transcodeExecutor.limitJobSlots(PQ_WORKER, 0));

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(workerOf(session)).contains(AV1_WORKER);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::preemptionPolicy)
        .containsExactly(PreemptionPolicy.NEVER);
  }

  // The hardware worker is the second choice, and loses its place after the server chose it.
  @ParameterizedTest(name = "makes room: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should start on the last free worker when other viewers take the last places of the two"
          + " workers that the server prefers")
  void shouldStartOnTheLastFreeWorkerWhenTheLastPlacesOfBothPreferredWorkersAreTaken(
      boolean makesRoom) {
    connectWithOnePlace(PQ_WORKER, writingPq(av1Nvenc()), libx264(), libx265());
    connectWithOnePlace(AV1_WORKER, av1Nvenc(), libx264(), libx265());
    connectWithOnePlace(SOFTWARE_WORKER, libsvtav1(), libx264(), libx265());
    if (makesRoom) {
      transcodeExecutor.makeRoomOn(PQ_WORKER, AV1_WORKER, SOFTWARE_WORKER);
    }

    probeResults.setDefaultProbe(hdr10HevcProbe());
    transcodeExecutor.runBeforeNextSlotCount(() -> {
      transcodeExecutor.limitJobSlots(PQ_WORKER, 0);
      transcodeExecutor.runBeforeNextStart(() -> transcodeExecutor.limitJobSlots(AV1_WORKER, 0));
    });

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertStartedWithoutMakingRoom(session, SOFTWARE_WORKER);
  }

  // Between two 8-bit SDR encodes that both keep up, ADR 0009 prefers H.264 to software AV1.
  @Test
  @DisplayName(
      "Should encode H.264 on the other free worker when the AV1 worker that was full at its start"
          + " looks free again")
  void shouldEncodeH264OnTheOtherFreeWorkerWhenTheAv1WorkerLooksFreeAgain() {
    connectWithOnePlace(PQ_WORKER, writingPq(av1Nvenc()));
    connectWithOnePlace(AV1_WORKER, av1Nvenc());
    connectWithOnePlace(SOFTWARE_WORKER, libsvtav1(), libx264());
    probeResults.setDefaultProbe(hdr10HevcProbe());
    transcodeExecutor.runBeforeNextSlotCount(() -> {
      transcodeExecutor.limitJobSlots(PQ_WORKER, 0);
      transcodeExecutor.runBeforeNextStart(() -> {
        transcodeExecutor.limitJobSlots(AV1_WORKER, 0);
        transcodeExecutor.duringNextStreamSessionEnd(
            () -> transcodeExecutor.limitJobSlots(AV1_WORKER, 1));
      });
    });

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertStartedWithoutMakingRoom(session, SOFTWARE_WORKER);
  }

  // ADR 0009 prefers H.264 to software AV1, but the free H.264 worker delivers no audio renditions.
  @ParameterizedTest(name = "makes room: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should encode AV1 in software on the free worker that delivers the audio renditions when the"
          + " free H.264 worker delivers none")
  void shouldEncodeAv1OnTheFreeWorkerThatDeliversTheAudioRenditionsWhenTheH264WorkerDoesNot(
      boolean makesRoom) {
    connectWithOnePlace(PQ_WORKER, writingPq(av1Nvenc()), libx264());
    connectWithOnePlace(H264_WORKER, libx264());
    connectWithOnePlace(SOFTWARE_WORKER, libsvtav1());
    if (makesRoom) {
      transcodeExecutor.makeRoomOn(PQ_WORKER, H264_WORKER, SOFTWARE_WORKER);
    }

    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(H264_WORKER);
    probeResults.setDefaultProbe(inEnglishAndFrench(hdr10HevcProbe()));
    transcodeExecutor.runBeforeNextSlotCount(() -> transcodeExecutor.limitJobSlots(PQ_WORKER, 0));

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertStartedWithoutMakingRoom(session, SOFTWARE_WORKER);
  }

  @ParameterizedTest(name = "makes room: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should start on the worker that has just become free when another viewer takes the last place"
          + " of the only free worker at the same time")
  void shouldStartOnTheWorkerThatHasJustBecomeFreeWhenTheOnlyFreeWorkerFillsUp(boolean makesRoom) {
    connectAFullWorkerThatEncodesInSoftware(makesRoom);
    probeResults.setDefaultProbe(hdr10HevcProbe());
    afterTheServerLookedForFreeEncoders(() -> {
      transcodeExecutor.limitJobSlots(SOFTWARE_WORKER, 1);
      transcodeExecutor.limitJobSlots(H264_WORKER, 0);
    });

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertStartedWithoutMakingRoom(session, SOFTWARE_WORKER);
  }

  @ParameterizedTest(name = "makes room: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should start on the worker that has just become free when only that worker delivers the audio"
          + " renditions and another worker is free")
  void shouldStartOnTheWorkerThatHasJustBecomeFreeWhenOnlyItDeliversTheAudioRenditions(
      boolean makesRoom) {
    connectAFullWorkerThatEncodesInSoftware(makesRoom);
    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(H264_WORKER);
    probeResults.setDefaultProbe(inEnglishAndFrench(hdr10HevcProbe()));
    afterTheServerLookedForFreeEncoders(() -> transcodeExecutor.limitJobSlots(SOFTWARE_WORKER, 1));

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertStartedWithoutMakingRoom(session, SOFTWARE_WORKER);
  }

  // The free worker delivers no audio renditions, so each round looks at the other worker again.
  @Test
  @DisplayName(
      "Should refuse the stream session for lack of capacity when the only eligible worker looks"
          + " free each time but is full at each start")
  void shouldRefuseForLackOfCapacityWhenTheOnlyEligibleWorkerIsFullAtEachStart() {
    connectWithOnePlace(AV1_WORKER, av1Nvenc());
    connectWithOnePlace(SOFTWARE_WORKER, libsvtav1());
    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(SOFTWARE_WORKER);
    probeResults.setDefaultProbe(inEnglishAndFrench(encodedSourceProbeBuilder().build()));
    fillBeforeEachStartAndFreeBeforeTheNextLook(AV1_WORKER);

    assertRefusedForLackOfCapacity(commandDeclaring(av1Declaration(List.of(CompatibleBase.SDR))));
  }

  private void fillBeforeEachStartAndFreeBeforeTheNextLook(ExecutionTargetId worker) {
    transcodeExecutor.runBeforeNextStart(() -> {
      transcodeExecutor.limitJobSlots(worker, 0);
      transcodeExecutor.runBeforeNextDecisionEncoderRead(() -> {
        transcodeExecutor.limitJobSlots(worker, 1);
        fillBeforeEachStartAndFreeBeforeTheNextLook(worker);
      });
    });
  }

  @ParameterizedTest(name = "makes room: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should start on the worker that has just become free when the server has ruled out the same"
          + " encoder on a worker without audio renditions")
  void shouldStartOnTheWorkerThatHasJustBecomeFreeWhenItsEncoderWasRuledOutOnAnotherWorker(
      boolean makesRoom) {
    connectTwoFreeWorkersWithoutAudioRenditions();
    if (makesRoom) {
      transcodeExecutor.makeRoomOn(PQ_WORKER, H264_WORKER, SOFTWARE_WORKER, RENDITION_WORKER);
    }

    afterTheServerRuledOutAnEncoder(() -> transcodeExecutor.limitJobSlots(RENDITION_WORKER, 1));

    var session = create(commandDeclaring(av1InPqAndH264Declaration()));

    assertThat(session.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertStartedWithoutMakingRoom(session, RENDITION_WORKER);
  }

  @Test
  @DisplayName(
      "Should refuse the stream session for lack of capacity when an encoder that the server ruled"
          + " out on one worker looks free on another but is full at each start")
  void shouldRefuseForLackOfCapacityWhenARuledOutEncoderIsFullAtEachStartOnAnotherWorker() {
    connectTwoFreeWorkersWithoutAudioRenditions();
    afterTheServerRuledOutAnEncoder(() -> {
      transcodeExecutor.limitJobSlots(RENDITION_WORKER, 1);
      fillBeforeEachStartAndFreeBeforeTheNextLook(RENDITION_WORKER);
    });

    assertRefusedForLackOfCapacity(commandDeclaring(av1InPqAndH264Declaration()));
  }

  // The full worker has the same encoder as one of the free workers, and delivers the renditions.
  private void connectTwoFreeWorkersWithoutAudioRenditions() {
    connectWithOnePlace(PQ_WORKER, writingPq(av1Nvenc()));
    connectWithOnePlace(H264_WORKER, h264Nvenc());
    connectWithOnePlace(SOFTWARE_WORKER, libx264());
    connectFull(RENDITION_WORKER, h264Nvenc());
    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(H264_WORKER);
    transcodeExecutor.refuseAudioRenditions(SOFTWARE_WORKER);
    probeResults.setDefaultProbe(inEnglishAndFrench(hdr10HevcProbe()));
  }

  private void afterTheServerRuledOutAnEncoder(Runnable change) {
    afterTheServerLookedForFreeEncoders(
        () -> transcodeExecutor.runBeforeNextDecisionEncoderRead(change));
  }

  private void connectAFullWorkerThatEncodesInSoftware(boolean makesRoom) {
    connectWithOnePlace(PQ_WORKER, writingPq(av1Nvenc()));
    connectWithOnePlace(H264_WORKER, h264Nvenc());
    connectFull(SOFTWARE_WORKER, libx264());
    if (makesRoom) {
      transcodeExecutor.makeRoomOn(PQ_WORKER, H264_WORKER, SOFTWARE_WORKER);
    }
  }

  // The preferred worker's last place is taken first, so the server looks for free encoders again.
  private void afterTheServerLookedForFreeEncoders(Runnable change) {
    transcodeExecutor.runBeforeNextSlotCount(() -> {
      transcodeExecutor.limitJobSlots(PQ_WORKER, 0);
      transcodeExecutor.runBeforeNextDecisionEncoderRead(change);
    });
  }

  private void assertStartedWithoutMakingRoom(StreamSession session, ExecutionTargetId worker) {
    assertThat(workerOf(session)).contains(worker);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::preemptionPolicy)
        .containsExactly(PreemptionPolicy.NEVER);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(LastPlaceTaken.class)
  @DisplayName(
      "Should ask the preferred worker for room when another viewer takes its last place and no"
          + " other worker is free")
  void shouldAskThePreferredWorkerForRoomWhenItsLastPlaceIsTakenAndNoOtherWorkerIsFree(
      LastPlaceTaken moment) {
    connectWithOnePlace(AV1_WORKER, av1Nvenc());
    connectFull(H264_WORKER, libx264());
    transcodeExecutor.makeRoomOn(AV1_WORKER, H264_WORKER);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    moment.steer.accept(transcodeExecutor, () -> transcodeExecutor.limitJobSlots(AV1_WORKER, 0));

    var session = create(commandDeclaring(av1AndH264Declaration()));

    assertThat(workerOf(session)).contains(AV1_WORKER);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::preemptionPolicy)
        .containsExactly(PreemptionPolicy.LEFT_VARIANT);
  }

  // A start at or past the media end starts no job attempt (ADR 0064), so it needs no room.
  @Test
  @DisplayName("Should ask no full worker for room when an encode resumes past the media end")
  void shouldAskNoFullWorkerForRoomWhenAnEncodeResumesPastTheMediaEnd() {
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());

    var session =
        create(
            commandDeclaring(defaultDeclarationBuilder().build())
                .startPosition(Optional.of(Duration.ofDays(1))));

    assertThat(session.startsAtOrPastMediaEnd()).isTrue();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName("Should ask no full worker for room when an encode has no frame rate")
  void shouldAskNoFullWorkerForRoomWhenAnEncodeHasNoFrameRate() {
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    probeResults.setDefaultProbe(
        encodedSourceProbeBuilder().framerate(OptionalDouble.empty()).build());

    assertRefusedForLackOfCapacity(commandDeclaring(defaultDeclarationBuilder().build()));
  }

  // Both encode AV1 in software. Only the worker that refuses to make room writes 10 bits and PQ.
  private void connectAv1WorkersOfWhichOnlyTheOneWithoutPqMakesRoom() {
    connectFull(AV1_WORKER, libsvtav1());
    connectFull(PQ_WORKER, writingPq(libsvtav1()));
    transcodeExecutor.setTargetSoftwareEncoders(AV1_WORKER, List.of(libsvtav1()));
    transcodeExecutor.setTargetSoftwareEncoders(PQ_WORKER, List.of(writingPq(libsvtav1())));
    transcodeExecutor.makeRoomOn(AV1_WORKER);
    transcodeExecutor.refuseRoomOn(PQ_WORKER);
  }

  private void connectWithOnePlace(ExecutionTargetId worker, WorkerVerifiedEncoder... encoders) {
    connectFull(worker, encoders);
    transcodeExecutor.limitJobSlots(worker, 1);
  }

  // The first worker takes the place of the rig's own one, which encodes every codec family.
  private void connectFull(ExecutionTargetId worker, WorkerVerifiedEncoder... encoders) {
    connectedWorkers.add(worker);
    Stream.of(encoders)
        .map(encoder -> encoder.backend().codecFamily())
        .forEach(encodedCodecFamilies::add);
    transcodeExecutor.setExecutionTargets(connectedWorkers);
    transcodeExecutor.setEncodableVideoCodecFamilies(encodedCodecFamilies);
    transcodeExecutor.setTargetEncoders(worker, List.of(encoders));
    transcodeExecutor.limitJobSlots(worker, 0);
  }

  private static MediaProbe inEnglishAndFrench(MediaProbe source) {
    return source.toBuilder()
        .streams(
            List.of(
                ProbeFixture.videoStreamBuilder(source).build(),
                ProbeFixture.audioStreamBuilder("aac")
                    .index(1)
                    .language(Optional.of("eng"))
                    .build(),
                ProbeFixture.audioStreamBuilder("aac")
                    .index(2)
                    .language(Optional.of("fra"))
                    .build()))
        .build();
  }

  private static ClientCapabilityDeclaration av1InPqAndH264Declaration() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                av1EntryBuilder()
                    .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                    .build(),
                h264EntryBuilder().build()))
        .build();
  }

  private static WorkerVerifiedEncoder writingPq(WorkerVerifiedEncoder encoder) {
    return WorkerVerifiedEncoder.builder()
        .backend(encoder.backend())
        .keyframeVerified(true)
        .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ))
        .build();
  }

  private CreateStreamSessionCommandBuilder commandDeclaring(
      ClientCapabilityDeclaration declaration) {
    return createStreamSessionCommandBuilder(rig.seedMediaFile().getId(), UUID.randomUUID())
        .capabilityDeclaration(declaration);
  }

  private StreamSession create(CreateStreamSessionCommandBuilder command) {
    return accepted(service.createSession(command.build()));
  }

  private void assertRefusedForLackOfCapacity(CreateStreamSessionCommandBuilder command) {
    assertThat(rejectionOf(service.createSession(command.build())))
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private Optional<ExecutionTargetId> workerOf(StreamSession session) {
    var started = transcodeExecutor.getStartedRequests().getLast();
    return transcodeExecutor.runningExecutionTarget(
        session.getRegistration(), started.variantLabel());
  }
}
