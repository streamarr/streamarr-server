package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.AV1;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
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
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.av1Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.hevcNvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Stream Session Left Variant Tests")
class StreamSessionLeftVariantTest {

  private static final ExecutionTargetId AV1_WORKER = new ExecutionTargetId("av1-worker");
  private static final ExecutionTargetId H264_WORKER = new ExecutionTargetId("h264-worker");
  private static final ExecutionTargetId HEVC_WORKER = new ExecutionTargetId("hevc-worker");
  private static final ExecutionTargetId NVENC_WORKER = new ExecutionTargetId("nvenc-worker");
  private static final ExecutionTargetId PQ_WORKER = new ExecutionTargetId("pq-worker");

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final StreamSessionService service = rig.service();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeSegmentStore segmentStore = rig.segmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final List<HeldSwitch> heldSwitches = new ArrayList<>();
  private SegmentDeliveryCoordinator coordinator = rig.coordinator();

  // Runs after a failed test too. A switch that cannot finish does not keep the next one held.
  @AfterEach
  void finishTheHeldSwitches() {
    assertSoftly(softly ->
        heldSwitches.forEach(
            held -> softly.assertThatCode(held::finish).doesNotThrowAnyException()));
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to admit a stream session when no worker"
          + " has room")
  void shouldStopAnotherStreamSessionsLeftVariantToAdmitAStreamSessionWhenNoWorkerHasRoom() {
    transcodeExecutor.limitJobSlots(3);
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var switching = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    switchTo1080p(switching);
    var other = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");

    var admitted = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(admitted.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(transcodeExecutor.isRunning(other.getRegistration(), "480p")).isTrue();
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName(
      "Should refuse another start of a stream session rather than stop its own left variant when"
          + " no worker has room")
  void shouldRefuseAnotherStartRatherThanStopItsOwnLeftVariantWhenNoWorkerHasRoom() {
    transcodeExecutor.limitJobSlots(2);
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var switching = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    switchTo1080p(switching);
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .registration(StreamSessionRegistration.forStartOf(switching.getStreamSessionId()))
            .options(defaultOptions())
            .build();

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // ADR 0009 prefers a family that a worker encodes in hardware to H.264.
  @Test
  @DisplayName(
      "Should encode AV1 when stopping another stream session's left variant frees a worker that"
          + " encodes AV1 in hardware and H.264 in software")
  void
      shouldEncodeAv1WhenStoppingAnotherStreamSessionsLeftVariantFreesAWorkerThatEncodesAv1InHardwareAndH264InSoftware() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264", "av1"));
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(av1Nvenc(), libx264()));
    transcodeExecutor.limitJobSlots(ExecutionTargetId.LOCAL, 2);
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var switching = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    switchTo1080p(switching);
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();

    var admitted = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName(
      "Should encode AV1 after stopping a left variant on the only worker that encodes AV1 in"
          + " hardware when the only H.264 worker is busy")
  void
      shouldEncodeAv1AfterStoppingALeftVariantOnTheOnlyWorkerThatEncodesAv1InHardwareWhenTheOnlyH264WorkerIsBusy() {
    useAnAv1WorkerWithTwoSlotsAndAnH264WorkerWithOne(av1Nvenc());
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var switching = createSession(seedMediaFile().getId(), av1AndH264Declaration());
    assertThat(switching.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    switchTo1080p(switching);
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
    var busy =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build());
    assertThat(busy.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();

    var admitted = accepted(service.createSession(createCommandDeclaring(av1AndH264Declaration())));

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName(
      "Should encode AV1 after stopping a left variant on the only AV1 worker when the only H.264"
          + " worker is busy")
  void shouldEncodeAv1AfterStoppingALeftVariantOnTheOnlyAv1WorkerWhenTheOnlyH264WorkerIsBusy() {
    useAnAv1WorkerWithTwoSlotsAndAnH264WorkerWithOne(libsvtav1());
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());
    var switching = createSession(seedMediaFile().getId(), declarationBuilderFor(AV1).build());
    switchTo1080p(switching);
    createSession(
        seedMediaFile().getId(),
        UUID.randomUUID(),
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();

    var admitted = accepted(service.createSession(createCommandDeclaring(av1AndH264Declaration())));

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName(
      "Should stop the left variant on the worker of the preferred codec family when the worker of"
          + " another codec family keeps one too")
  void shouldStopTheLeftVariantOnThePreferredFamilysWorkerWhenAnotherFamilysWorkerKeepsOneToo() {
    useAnAv1WorkerWithTwoSlotsAndAnH264WorkerWithOne(av1Nvenc());
    transcodeExecutor.limitJobSlots(H264_WORKER, 2);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    var onH264 = keepALeftVariant(declarationBuilderFor(H264).build());
    var onAv1 = keepALeftVariant(declarationBuilderFor(AV1).build());

    var admitted = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(onAv1.runningVariants()).containsExactly("1080p");
    assertThat(onH264.runningVariants()).containsExactly("480p", "1080p");
  }

  // The server looks at the stream sessions in an order that their IDs decide, so each of the two
  // workers has the first one once.
  @ParameterizedTest
  @CsvSource({
    "00000000-0000-0000-0000-000000000001, 00000000-0000-0000-0000-000000000002",
    "00000000-0000-0000-0000-000000000002, 00000000-0000-0000-0000-000000000001"
  })
  @DisplayName(
      "Should stop the left variant on a worker that writes PQ when a worker without PQ keeps one"
          + " too")
  void shouldStopTheLeftVariantOnAWorkerThatWritesPqWhenAWorkerWithoutPqKeepsOneToo(
      UUID withoutPqId, UUID withPqId) {
    useAnAv1WorkerWithoutPqAndOneThatWritesPq();
    transcodeExecutor.limitJobSlots(PQ_WORKER, 2);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    var withoutPq = switchTo1080p(createAv1Session(withoutPqId));
    var withPq = switchTo1080p(createAv1Session(withPqId));
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var admitted =
        createSession(
            seedMediaFile().getId(),
            av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ)));

    assertThat(admitted.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.hdr(VideoRange.PQ));
    assertThat(withPq.runningVariants()).containsExactly("1080p");
    assertThat(withoutPq.runningVariants()).containsExactly("480p", "1080p");
  }

  private StreamSession createAv1Session(UUID streamSessionId) {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .registration(reg(streamSessionId))
                .capabilityDeclaration(declarationBuilderFor(AV1).build())
                .build()));
  }

  @Test
  @DisplayName(
      "Should stop the left variant on a worker that writes the preferred codec family in 8-bit SDR"
          + " when the worker of another codec family keeps one too")
  void shouldStopTheLeftVariantOfThePreferredFamilyIn8BitSdrWhenAnotherFamilysWorkerKeepsOneToo() {
    var onAv1 = keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy();
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1", "h264"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER, PQ_WORKER, H264_WORKER));
    transcodeExecutor.setTargetEncoders(H264_WORKER, List.of(libx264()));
    transcodeExecutor.limitJobSlots(H264_WORKER, 2);
    var onH264 = keepALeftVariant(declarationBuilderFor(H264).build());
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var admitted =
        createSession(
            seedMediaFile().getId(),
            declarationBuilderFor(AV1, H264)
                .video(
                    List.of(
                        av1EntryBuilder()
                            .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                            .build(),
                        h264EntryBuilder().build()))
                .build());

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(onAv1.runningVariants()).containsExactly("1080p");
    assertThat(onH264.runningVariants()).containsExactly("480p", "1080p");
  }

  // The full H.264 worker keeps no left variant. While the server looks for one there, the HEVC
  // worker offers its hardware encoder again, and hardware ranks HEVC before AV1 (ADR 0009).
  @Test
  @DisplayName(
      "Should encode HEVC in place of its HEVC worker's left variant when that worker offers its"
          + " hardware encoder again while the server looks for room to encode H.264")
  void shouldEncodeHevcWhenItsWorkerOffersHardwareAgainWhileTheServerLooksForRoomForH264() {
    useASoftwareWorkerForEachCodecFamily();
    createSession(seedMediaFile().getId(), declarationBuilderFor(H264).build());
    var onAv1 = keepALeftVariant(declarationBuilderFor(AV1).build());
    var onHevc = keepALeftVariant(declarationBuilderFor(HEVC).build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();
    transcodeExecutor.runBeforeNextRunningExecutionTargetRead(
        () -> transcodeExecutor.setTargetEncoders(HEVC_WORKER, List.of(hevcNvenc())));

    var admitted =
        createSession(seedMediaFile().getId(), declarationBuilderFor(AV1, HEVC, H264).build());

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("hevc");
    assertThat(onHevc.runningVariants()).containsExactly("1080p");
    assertThat(onAv1.runningVariants()).containsExactly("480p", "1080p");
  }

  // Only H.264 keeps the source's frame rate, so the server looks for room there first. That stop
  // fails, and the only worker with a hardware HEVC encoder has left by then.
  @Test
  @DisplayName(
      "Should encode AV1 in place of its AV1 worker's left variant when the only worker with a"
          + " hardware HEVC encoder leaves while the stop of an H.264 left variant fails")
  void shouldEncodeAv1WhenTheHardwareHevcWorkerLeavesWhileTheStopOfAnH264LeftVariantFails() {
    useASoftwareWorkerForEachCodecFamily();
    transcodeExecutor.limitJobSlots(H264_WORKER, 2);
    transcodeExecutor.setExecutionTargets(
        List.of(AV1_WORKER, HEVC_WORKER, H264_WORKER, NVENC_WORKER));
    transcodeExecutor.setTargetEncoders(NVENC_WORKER, List.of(hevcNvenc()));
    transcodeExecutor.limitJobSlots(NVENC_WORKER, 0);
    var onAv1 = keepALeftVariant(declarationBuilderFor(AV1).build());
    var onHevc = keepALeftVariant(declarationBuilderFor(HEVC).build());
    var onH264 = keepALeftVariant(declarationBuilderFor(H264).build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();
    transcodeExecutor.failOnStopVariant(onH264.session.getStreamSessionId());
    transcodeExecutor.runBeforeNextRunningExecutionTargetRead(
        () -> transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER, HEVC_WORKER, H264_WORKER)));

    var admitted =
        createSession(
            seedMediaFile().getId(),
            defaultDeclarationBuilder()
                .video(
                    List.of(
                        av1EntryBuilder().maxFrameRate(15).build(),
                        hevcEntryBuilder().maxFrameRate(15).build(),
                        h264EntryBuilder().build()))
                .build());

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(onAv1.runningVariants()).containsExactly("1080p");
    assertThat(onHevc.runningVariants()).containsExactly("480p", "1080p");
    assertThat(onH264.runningVariants()).containsExactly("480p", "1080p");
  }

  // Each worker encodes one codec family in software. The AV1 and HEVC workers have room for a
  // stream session that switches variants, and the H.264 worker for one variant. No client of
  // these tests plays the source without an encode.
  private void useASoftwareWorkerForEachCodecFamily() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1", "hevc", "h264"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER, HEVC_WORKER, H264_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of(libsvtav1()));
    transcodeExecutor.setTargetEncoders(HEVC_WORKER, List.of(libx265()));
    transcodeExecutor.setTargetEncoders(H264_WORKER, List.of(libx264()));
    transcodeExecutor.limitJobSlots(AV1_WORKER, 2);
    transcodeExecutor.limitJobSlots(HEVC_WORKER, 2);
    transcodeExecutor.limitJobSlots(H264_WORKER, 1);
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().videoCodec("vp9").build());
  }

  // The free H.264 worker delivers no audio renditions (ADR 0043), so only the full worker can run
  // the session. Stopping the left variant there also frees its hardware AV1 encoder.
  @Test
  @DisplayName(
      "Should encode AV1 when stopping a left variant frees the only worker that delivers the audio"
          + " renditions and the H.264 worker with room delivers none")
  void shouldEncodeAv1WhenStoppingALeftVariantFreesTheOnlyWorkerThatDeliversTheAudioRenditions() {
    useAnAv1WorkerWithTwoSlotsAndAnH264WorkerWithOne(av1Nvenc());
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of(av1Nvenc(), libx264()));
    transcodeExecutor.setDeliversAudioRenditions(true);
    transcodeExecutor.refuseAudioRenditions(H264_WORKER);
    var probe = encodedSourceProbeBuilder();
    probeResults.setDefaultProbe(
        probe
            .streams(
                List.of(
                    ProbeFixture.videoStreamBuilder(probe.build()).build(),
                    ProbeFixture.audioStreamBuilder("aac")
                        .index(1)
                        .language(Optional.of("eng"))
                        .build(),
                    ProbeFixture.audioStreamBuilder("aac")
                        .index(2)
                        .language(Optional.of("fra"))
                        .build()))
            .build());
    var switching = keepALeftVariant(av1AndH264Declaration());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).containsExactly("h264");

    var admitted = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(admitted.getTranscodeDecision().audioRenditionStreamIndexes()).containsExactly(1, 2);
    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(switching.runningVariants()).containsExactly("1080p");
  }

  // A start at or past the media end starts no job attempt (ADR 0064), so it needs no room.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant when an encode resumes past the media end"
          + " while no encoder is free")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenAnEncodeResumesPastTheMediaEnd() {
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    transcodeExecutor.setEncodeSlots(Map.of("h264", 2));
    var switching = keepALeftVariant(defaultDeclarationBuilder().build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();

    var finished =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .startPosition(Optional.of(Duration.ofDays(1)))
                    .build()));

    assertThat(finished.startsAtOrPastMediaEnd()).isTrue();
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
  }

  // The worker offers a free encoder, and only the later check for room would find it full.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant when an encode has no frame rate and the"
          + " worker with a free encoder has no room")
  void
      shouldKeepAnotherStreamSessionsLeftVariantWhenAnEncodeHasNoFrameRateAndTheWorkerWithAFreeEncoderHasNoRoom() {
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    transcodeExecutor.limitJobSlots(2);
    var switching = keepALeftVariant(defaultDeclarationBuilder().build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).contains("h264");
    probeResults.setDefaultProbe(
        encodedSourceProbeBuilder().framerate(OptionalDouble.empty()).build());

    var outcome =
        service.createSession(createCommandDeclaring(defaultDeclarationBuilder().build()));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.FrameRateUnknown()));
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
  }

  // Only the busy worker's AV1 encoder writes PQ, and only the other AV1 worker keeps a left
  // variant. Stopping it frees a worker that encodes AV1 in 8-bit SDR, so the stop tries that
  // format before it gives up on AV1 (#397).
  @Test
  @DisplayName(
      "Should encode 8-bit SDR AV1 after stopping a left variant on a worker without PQ when the"
          + " only worker that writes PQ is busy")
  void shouldEncode8BitSdrAv1AfterStoppingALeftVariantOnAWorkerWithoutPqWhenThePqWorkerIsBusy() {
    var left = keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy();
    var switching = left.session;
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var admitted =
        accepted(
            service.createSession(
                createCommandDeclaring(
                    av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ)))));

    assertThat(admitted.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(admitted.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  // #58: the client declares H.265 Main 10 in PQ and H.265 Main in SDR as separate entries, and
  // its Main 10 entry stops below the source's level, so the source is encoded. Only the busy
  // worker's libx265 writes PQ, so the stop tries 8-bit SDR in H.265 Main, not Main 10.
  @Test
  @DisplayName(
      "Should encode 8-bit SDR HEVC Main after stopping a left variant on a worker without PQ when"
          + " the only worker that writes PQ in Main 10 is busy")
  void
      shouldEncode8BitSdrHevcMainAfterStoppingALeftVariantOnAWorkerWithoutPqWhenThePqWorkerIsBusy() {
    var pqWorker = new ExecutionTargetId("pq-worker");
    var sdrWorker = new ExecutionTargetId("sdr-worker");
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("hevc"));
    transcodeExecutor.setExecutionTargets(List.of(sdrWorker, pqWorker));
    transcodeExecutor.setTargetEncoders(sdrWorker, List.of(libx265()));
    transcodeExecutor.setTargetEncoders(
        pqWorker,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(libx265().backend())
                .keyframeVerified(true)
                .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ))
                .build()));
    transcodeExecutor.limitJobSlots(sdrWorker, 2);
    transcodeExecutor.limitJobSlots(pqWorker, 1);
    var switching = createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC).build());
    switchTo1080p(switching);
    createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC).build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var admitted =
        accepted(
            service.createSession(
                createCommandDeclaring(
                    declarationBuilderFor(HEVC)
                        .video(
                            List.of(
                                hevcEntryBuilder()
                                    .compatibleBases(List.of(CompatibleBase.PQ))
                                    .codecProfiles(
                                        List.of(
                                            VideoCodecProfileCapability.builder()
                                                .profile(VideoCodecProfile.HEVC_MAIN_10)
                                                .maxLevel(41)
                                                .build()))
                                    .build(),
                                hevcEntryBuilder()
                                    .maxBitDepth(8)
                                    .codecProfiles(
                                        List.of(
                                            VideoCodecProfileCapability.builder()
                                                .profile(VideoCodecProfile.HEVC_MAIN)
                                                .maxLevel(51)
                                                .build()))
                                    .build()))
                        .build())));

    assertThat(admitted.getTranscodeDecision().encodeCodecProfile())
        .contains(EncodeCodecProfile.HEVC_MAIN);
    assertThat(admitted.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(switching.getVariantHandles()).containsOnlyKeys("1080p");
  }

  // The client takes AV1 only in PQ, so an 8-bit SDR encode on the freed worker would not play
  // and stopping the left variant would only cost its player the switch back.
  @Test
  @DisplayName(
      "Should keep a left variant on a worker without PQ when the client accepts AV1 only in PQ"
          + " and the only worker that writes PQ is busy")
  void shouldKeepALeftVariantOnAWorkerWithoutPqWhenTheClientAcceptsAv1OnlyInPq() {
    var left = keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy();
    var switching = left.session;
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var outcome =
        service.createSession(createCommandDeclaring(av1Declaration(List.of(CompatibleBase.PQ))));

    assertThat(rejectionOf(outcome))
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(transcodeExecutor.isRunning(switching.getRegistration(), "480p")).isTrue();
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // ADR 0100: a software continuation keeps the failed encode's range, so an 8-bit SDR encode on
  // the freed worker would not continue a PQ encode, and the stop would cost the player its switch.
  @Test
  @DisplayName(
      "Should keep a left variant on a worker without PQ when a PQ encode continues in software"
          + " and the only worker whose software encoder writes PQ is busy")
  void shouldKeepALeftVariantOnAWorkerWithoutPqWhenAPqEncodeContinuesInSoftware() {
    var left = keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy();
    var switching = left.session;
    giveTheAv1WorkersSoftwareEncodersAndThePqWorkerOneThatWritesPq();
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(
                    av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ)))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .softwareContinuation(
                    Optional.of(new SoftwareContinuation("av1", EncodeFormat.hdr(VideoRange.PQ))))
                .build());

    assertThat(rejectionOf(outcome))
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(transcodeExecutor.isRunning(switching.getRegistration(), "480p")).isTrue();
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // ADR 0100: 8-bit SDR keeps the range of a 10-bit SDR encode, so the left variant on the worker
  // without 10 bits makes room for the software continuation, as it does for any encode.
  @Test
  @DisplayName(
      "Should continue a 10-bit SDR encode in 8-bit SDR on a worker without 10 bits when a left"
          + " variant stopped there frees its slot and the only worker whose software encoder"
          + " writes 10 bits is busy")
  void
      shouldContinueA10BitSdrEncodeIn8BitSdrOnAWorkerWithout10BitsWhenAStoppedLeftVariantFreesIt() {
    var left = keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy();
    giveTheAv1WorkersSoftwareEncodersAndThePqWorkerOneThatWritesPq();
    probeResults.setDefaultProbe(
        hevcMain10Probe(
            new VideoDynamicRange(CompatibleBase.SDR, Presence.ABSENT, new DolbyVision.Absent())));

    var continued =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .capabilityDeclaration(av1Declaration(List.of(CompatibleBase.SDR)))
                    .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                    .softwareContinuation(
                        Optional.of(new SoftwareContinuation("av1", EncodeFormat.SDR_10_BIT)))
                    .build()));

    var started = transcodeExecutor.getStartedRequests().getLast();
    assertThat(started.registration().streamSessionId()).isEqualTo(continued.getStreamSessionId());
    assertThat(started.transcodeDecision().videoEncodeFormat()).isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(started.transcodeDecision().softwareEncoder()).isTrue();
    assertThat(
            transcodeExecutor.runningExecutionTarget(
                started.registration(), started.variantLabel()))
        .contains(AV1_WORKER);
    assertThat(transcodeExecutor.isRunning(left.session.getRegistration(), "480p")).isFalse();
  }

  // The AV1 worker's software encoder writes 8-bit SDR alone, and the busy PQ worker's writes PQ.
  private void giveTheAv1WorkersSoftwareEncodersAndThePqWorkerOneThatWritesPq() {
    transcodeExecutor.setTargetSoftwareEncoders(AV1_WORKER, List.of(libsvtav1()));
    transcodeExecutor.setTargetSoftwareEncoders(
        PQ_WORKER,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(libsvtav1().backend())
                .keyframeVerified(true)
                .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ))
                .build()));
  }

  // The decision after the stop reads the freed worker's encoders again, and the hardware encoder
  // that failed earlier in the playback session stays out of them there too (ADR 0100).
  @Test
  @DisplayName(
      "Should encode 8-bit SDR with the software encoder on a worker that a stopped left variant"
          + " frees when its hardware encoder writes PQ but failed earlier in the playback session")
  void
      shouldEncode8BitSdrWithTheSoftwareEncoderOnAFreedWorkerWhenItsHardwareEncoderFailedEarlier() {
    var left = keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy();
    transcodeExecutor.setTargetEncoders(
        AV1_WORKER,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(av1Nvenc().backend())
                .keyframeVerified(true)
                .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ))
                .build()));
    transcodeExecutor.setTargetSoftwareEncoders(AV1_WORKER, List.of(libsvtav1()));
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .capabilityDeclaration(
                        av1Declaration(List.of(CompatibleBase.SDR, CompatibleBase.PQ)))
                    .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                    .build()));

    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
    assertThat(session.getTranscodeDecision().softwareEncoder()).isTrue();
    var started = transcodeExecutor.getStartedRequests().getLast();
    assertThat(started.registration().streamSessionId()).isEqualTo(session.getStreamSessionId());
    assertThat(
            transcodeExecutor.runningExecutionTarget(
                started.registration(), started.variantLabel()))
        .contains(AV1_WORKER);
    assertThat(transcodeExecutor.isRunning(left.session.getRegistration(), "480p")).isFalse();
  }

  // An SDR AV1 session keeps 480p as its left variant on the AV1 worker without PQ while it
  // switches to 1080p there, and another session fills the only worker whose AV1 encoder writes PQ.
  private HeldSwitch keepALeftVariantOnAnSdrAv1WorkerWhileTheOnlyPqWorkerIsBusy() {
    useAnAv1WorkerWithoutPqAndOneThatWritesPq();
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());
    var left = keepALeftVariant(declarationBuilderFor(AV1).build());
    createSession(seedMediaFile().getId(), declarationBuilderFor(AV1).build());
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();
    return left;
  }

  // The AV1 worker can run two encodes, and the worker whose AV1 encoder writes PQ can run one.
  private void useAnAv1WorkerWithoutPqAndOneThatWritesPq() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER, PQ_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of(libsvtav1()));
    transcodeExecutor.setTargetEncoders(
        PQ_WORKER,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(libsvtav1().backend())
                .keyframeVerified(true)
                .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ))
                .build()));
    transcodeExecutor.limitJobSlots(AV1_WORKER, 2);
    transcodeExecutor.limitJobSlots(PQ_WORKER, 1);
  }

  // A new stream session keeps 480p as its left variant while it switches to 1080p.
  private HeldSwitch keepALeftVariant(ClientCapabilityDeclaration declaration) {
    return switchTo1080p(createSession(seedMediaFile().getId(), declaration));
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when a stream session whose encode has no"
          + " frame rate is refused while no encoder has a free slot")
  void
      shouldKeepAnotherStreamSessionsLeftVariantWhenAStreamSessionWhoseEncodeHasNoFrameRateIsRefusedWhileNoEncoderHasAFreeSlot() {
    var probe = defaultProbeBuilder().videoCodec("hevc").bitrate(8_000_000L);
    probeResults.setDefaultProbe(probe.framerate(OptionalDouble.of(23.976)).build());
    transcodeExecutor.setEncodeSlots(Map.of("h264", 2));
    var switching = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    switchTo1080p(switching);
    assertThat(transcodeExecutor.encoders(FREE_NOW).codecFamilies()).isEmpty();
    probeResults.setDefaultProbe(probe.framerate(OptionalDouble.empty()).build());

    var outcome =
        service.createSession(
            createStreamSessionCommand(
                seedMediaFile().getId(), UUID.randomUUID(), defaultOptions()));

    assertThat(rejectionOf(outcome))
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(transcodeExecutor.isRunning(switching.getRegistration(), "480p")).isTrue();
    assertThat(switching.getVariantHandles()).containsOnlyKeys("480p", "1080p");
  }

  // No other stream session keeps a left variant here. The encoder becomes free right after the
  // server asked whether one could make room.
  @Test
  @DisplayName(
      "Should start an encode when an encoder becomes free while the server finds no left variant to"
          + " stop")
  void shouldStartAnEncodeWhenAnEncoderBecomesFreeWhileTheServerFindsNoLeftVariantToStop() {
    var executor =
        new FakeTranscodeExecutor() {
          @Override
          public int availableSlots(VariantRequirements requirements) {
            var slots = super.availableSlots(requirements);
            setEncodeSlots(Map.of("h264", 1));
            return slots;
          }
        };
    executor.setEncodeSlots(Map.of("h264", 0));
    probeResults.setDefaultProbe(encodedSourceProbeBuilder().build());

    var session =
        accepted(
            serviceWith(executor, runtimeRegistry)
                .createSession(createCommandDeclaring(defaultDeclarationBuilder().build())));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(executor.isRunning(session.getRegistration(), "480p")).isTrue();
    assertThat(executor.getRunningCount()).isOne();
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isZero();
  }

  // One worker encodes only AV1 with the given encoder and has two job slots; another encodes only
  // H.264 in software and has one.
  private void useAnAv1WorkerWithTwoSlotsAndAnH264WorkerWithOne(WorkerVerifiedEncoder av1Encoder) {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264", "av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER, H264_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of(av1Encoder));
    transcodeExecutor.setTargetEncoders(H264_WORKER, List.of(libx264()));
    transcodeExecutor.limitJobSlots(AV1_WORKER, 2);
    transcodeExecutor.limitJobSlots(H264_WORKER, 1);
  }

  // The player plays 480p, then asks for 1080p. The session keeps 480p as its left variant while
  // that request finds no segment. The switch finishes after the test.
  private HeldSwitch switchTo1080p(StreamSession session) {
    upload(session, "480p", "480p/segment0.m4s");
    assertThat(coordinator.deliver(session.getRegistration(), "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var switching = new HeldSwitch(session);
    heldSwitches.add(switching);
    switching.awaitTheMiss();
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
    return switching;
  }

  // Holds the request for 1080p right after it finds no segment. It holds no session mutex there,
  // so a stop can always take that mutex.
  private final class HeldSwitch {

    private final StreamSession session;
    private final CountDownLatch missed = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CompletableFuture<SegmentDelivery> delivery;

    private HeldSwitch(StreamSession session) {
      this.session = session;
      segmentStore.afterNextMiss(this::hold);
      delivery =
          CompletableFuture.supplyAsync(
              () -> coordinator.deliver(session.getRegistration(), "1080p", "1080p/segment1.m4s"),
              Thread::startVirtualThread);
    }

    private void hold() {
      missed.countDown();
      awaitWithinBound(release);
    }

    private void awaitTheMiss() {
      awaitWithinBound(missed);
    }

    private List<String> runningVariants() {
      return Stream.of("480p", "1080p")
          .filter(label -> transcodeExecutor.isRunning(session.getRegistration(), label))
          .toList();
    }

    private void finish() {
      try {
        upload(session, "1080p", "1080p/segment1.m4s");
      } finally {
        release.countDown();
      }

      assertThat(delivery)
          .succeedsWithin(Duration.ofSeconds(5))
          .isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while a segment request was held", e);
    }
  }

  // Stores the segment, then wakes the requests held on its variant, as a worker's upload does.
  private void upload(StreamSession session, String variantLabel, String segmentName) {
    segmentStore.addSegment(session.getRegistration(), segmentName, new byte[] {1});
    transcodeExecutor.heldSegmentRequests().wakeVariant(session.getRegistration(), variantLabel);
  }

  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    var second = rig.toBuilder().transcodeExecutor(executor).runtimeRegistry(registry).build();
    coordinator = second.coordinator();
    return second.service();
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

  private CreateStreamSessionCommand createCommandDeclaring(
      ClientCapabilityDeclaration declaration) {
    return rig.createCommandDeclaring(declaration);
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }
}
