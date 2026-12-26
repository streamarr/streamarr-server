package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoCopyFeature;
import com.streamarr.transcode.v1.VideoEncodeFeature;
import com.streamarr.transcode.v1.WorkerCapabilities;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Remote Transcode Executor Tests")
class RemoteTranscodeExecutorTest {

  private static final Path SOURCE_ROOT = Path.of("/media");

  private static final WorkerSessionServerConfiguration CONFIGURATION =
      serverConfigurationBuilder().build();

  private final WorkerSessionServer server = new WorkerSessionServer(CONFIGURATION);

  @Test
  @DisplayName("Should reject incomplete requirements when querying targets or slots")
  void shouldRejectIncompleteRequirementsWhenQueryingTargetsOrSlots() {
    var executor = new RemoteTranscodeExecutor(sessions(), UUID.randomUUID(), SOURCE_ROOT);
    var decision = TranscodeDecision.builder().build();
    var pinnedEncoder = WorkerVerifiedEncoderFixture.libx264();

    assertThatNullPointerException()
        .isThrownBy(() -> VariantRequirements.pinned(decision, null))
        .withMessageContaining("pinnedEncoder");
    assertThatNullPointerException()
        .isThrownBy(() -> VariantRequirements.pinned(null, pinnedEncoder))
        .withMessageContaining("decision");
    assertThatNullPointerException()
        .isThrownBy(() -> executor.availableSlots(null))
        .withMessageContaining("requirements");
    assertThatNullPointerException()
        .isThrownBy(() -> executor.executionTargets(null))
        .withMessageContaining("requirements");
  }

  @Test
  @DisplayName(
      "Should report only the codec families that a connected worker encodes in hardware when the"
          + " worker also encodes another family in software")
  void
      shouldReportOnlyTheCodecFamiliesThatAConnectedWorkerEncodesInHardwareWhenTheWorkerAlsoEncodesAnotherFamilyInSoftware()
          throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      try (var worker =
          LoopbackWorker.registrar(sessions)
              .register(
                  channel,
                  WORKER_ID,
                  keyframeVerifiedHardwareEncoder(
                      VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"),
                  softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264"))) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);

        var free = executor.encoders(FREE_NOW);
        assertThat(free.codecFamilies()).containsExactlyInAnyOrder("h264", "av1");
        assertThat(free.hardwareCodecFamilies()).containsExactly("av1");
        assertThat(executor.encoders(VERIFIED)).isEqualTo(free);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName(
      "Should start an AV1 variant on the worker that encodes AV1 in hardware when a worker that"
          + " encodes AV1 in software registered first and also has a free slot")
  void
      shouldStartAnAv1VariantOnTheWorkerThatEncodesAv1InHardwareWhenAWorkerThatEncodesAv1InSoftwareRegisteredFirstAndAlsoHasAFreeSlot()
          throws Exception {
    var softwareWorkerId = WORKER_ID;
    var hardwareWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    try (var sessions = sessions()) {
      sessions.start();
      var softwareChannel = plaintextChannelBuilder(server.port(), softwareWorkerId).build();
      var hardwareChannel = plaintextChannelBuilder(server.port(), hardwareWorkerId).build();
      try (var softwareWorker =
              LoopbackWorker.registrar(sessions)
                  .register(
                      softwareChannel,
                      softwareWorkerId,
                      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"));
          var hardwareWorker =
              LoopbackWorker.registrar(sessions)
                  .register(
                      hardwareChannel,
                      hardwareWorkerId,
                      keyframeVerifiedHardwareEncoder(
                          VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "av1_nvenc"))) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);

        var handle = executor.start(av1EncodeRequestBuilder().build());

        assertThat(hardwareWorker.nextJobs(1))
            .singleElement()
            .extracting(job -> fromProto(job.getJobAttemptId()))
            .isEqualTo(handle.attemptId());
      } finally {
        softwareChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        hardwareChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  // ADR 0036: a worker that does not list the planned output receives no copy that carries one.
  // Admission and capacity reclamation count the same workers that dispatch would use.
  @Test
  @DisplayName(
      "Should leave a copy's slots unbounded and offer targets only on workers that list the planned"
          + " output when a decision copies a PQ source")
  void
      shouldLeaveACopysSlotsUnboundedAndOfferTargetsOnlyOnWorkersThatListThePlannedOutputWhenCopyingAPqSource()
          throws Exception {
    var plannedOutputWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    try (var sessions = sessions()) {
      sessions.start();
      var olderChannel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      var plannedOutputChannel =
          plaintextChannelBuilder(server.port(), plannedOutputWorkerId).build();
      try (var olderWorker =
              LoopbackWorker.registrar(sessions)
                  .register(olderChannel, WORKER_ID, WorkerCapabilities.newBuilder());
          var plannedOutputWorker =
              LoopbackWorker.registrar(sessions)
                  .register(
                      plannedOutputChannel,
                      plannedOutputWorkerId,
                      WorkerCapabilities.newBuilder()
                          .addVideoCopyFeatures(
                              VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT))) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
        var pqCopy = VariantRequirements.initial(copyDecision(CompatibleBase.PQ));
        var sdrCopy = VariantRequirements.initial(copyDecision(CompatibleBase.SDR));

        assertThat(executor.availableSlots(pqCopy)).isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
        assertThat(executor.executionTargets(pqCopy)).hasSize(1);
        assertThat(executor.availableSlots(sdrCopy)).isEqualTo(ConnectedWorkers.UNBOUNDED_SLOTS);
        assertThat(executor.executionTargets(sdrCopy))
            .hasSize(2)
            .containsAll(executor.executionTargets(pqCopy));
      } finally {
        olderChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        plannedOutputChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  // ADR 0036: the decision plans a copy that needs the planned output or a rewrite only when a
  // connected worker lists them, so the executor reports what each worker lists.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @Test
  @DisplayName(
      "Should report each connected worker's planned output and rewrites when the workers register")
  void shouldReportEachConnectedWorkersPlannedOutputAndRewritesWhenTheWorkersRegister()
      throws Exception {
    var strippingWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    try (var sessions = sessions()) {
      sessions.start();
      var olderChannel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      var strippingChannel = plaintextChannelBuilder(server.port(), strippingWorkerId).build();
      try (var olderWorker =
              LoopbackWorker.registrar(sessions)
                  .register(olderChannel, WORKER_ID, WorkerCapabilities.newBuilder());
          var strippingWorker =
              LoopbackWorker.registrar(sessions)
                  .register(
                      strippingChannel,
                      strippingWorkerId,
                      WorkerCapabilities.newBuilder()
                          .addVideoCopyFeatures(VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT)
                          .addBitstreamRewrites(
                              com.streamarr.transcode.v1.BitstreamRewrite
                                  .BITSTREAM_REWRITE_STRIP_HDR10_PLUS)
                          .addBitstreamRewrites(
                              com.streamarr.transcode.v1.BitstreamRewrite
                                  .BITSTREAM_REWRITE_CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1))) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);

        assertThat(executor.videoCopySupportByWorker())
            .containsExactlyInAnyOrder(
                WorkerVideoCopySupport.builder()
                    .plannedOutput(false)
                    .bitstreamRewrites(Set.of())
                    .build(),
                WorkerVideoCopySupport.builder()
                    .plannedOutput(true)
                    .bitstreamRewrites(
                        Set.of(
                            BitstreamRewrite.STRIP_HDR10_PLUS,
                            BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1))
                    .build());
      } finally {
        olderChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        strippingChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  // ADR 0043: a stream session delivers audio renditions only when a connected worker lists them,
  // and multiplexes its audio otherwise.
  @Test
  @DisplayName(
      "Should deliver audio renditions only once a connected worker lists them when an older worker"
          + " is connected")
  void shouldDeliverAudioRenditionsOnlyOnceAConnectedWorkerListsThemWhenAnOlderWorkerIsConnected()
      throws Exception {
    var listingWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    try (var sessions = sessions()) {
      sessions.start();
      var olderChannel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      var listingChannel = plaintextChannelBuilder(server.port(), listingWorkerId).build();
      try (var olderWorker =
          LoopbackWorker.registrar(sessions)
              .register(olderChannel, WORKER_ID, WorkerCapabilities.newBuilder())) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);

        assertThat(executor.deliversAudioRenditions()).isFalse();

        try (var listingWorker =
            LoopbackWorker.registrar(sessions)
                .register(
                    listingChannel,
                    listingWorkerId,
                    WorkerCapabilities.newBuilder()
                        .addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS))) {

          assertThat(executor.deliversAudioRenditions()).isTrue();
        }
      } finally {
        olderChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        listingChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  // A worker that lists no audio renditions refuses a job that delivers them (#1025), so a session
  // that delivers them chooses among the encoders of the other workers (#1211).
  @Test
  @DisplayName(
      "Should offer a decision only the encoders of workers that deliver its audio renditions when a"
          + " hardware worker lists none")
  void
      shouldOfferADecisionOnlyTheEncodersOfWorkersThatDeliverItsAudioRenditionsWhenAHardwareWorkerListsNone()
          throws Exception {
    var renditionsWorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    var decision = h264EncodeWithAudioRenditions();
    try (var sessions = sessions()) {
      sessions.start();
      var hardwareChannel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      var renditionsChannel = plaintextChannelBuilder(server.port(), renditionsWorkerId).build();
      try (var _ =
              LoopbackWorker.registrar(sessions)
                  .register(
                      hardwareChannel,
                      WORKER_ID,
                      keyframeVerifiedHardwareEncoder(
                          VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
          var _ =
              LoopbackWorker.registrar(sessions)
                  .register(
                      renditionsChannel,
                      renditionsWorkerId,
                      WorkerCapabilities.newBuilder()
                          .addVideoEncoders(
                              softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264"))
                          .addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS))) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);

        assertThat(chosenEncoder(executor.encoders(FREE_NOW), decision)).contains("h264_nvenc");
        assertThat(chosenEncoder(executor.encoders(FREE_NOW, decision), decision))
            .contains("libx264");
        assertThat(chosenEncoder(executor.encoders(VERIFIED, decision), decision))
            .contains("libx264");
      } finally {
        hardwareChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        renditionsChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName("Should start a pinned attempt when the worker's offer lists extra features")
  void shouldStartAPinnedAttemptWhenTheWorkersOfferListsExtraFeatures() throws Exception {
    var offer =
        softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1").toBuilder()
            .setKeyframeVerified(true)
            .addEncodeFeatures(VideoEncodeFeature.VIDEO_ENCODE_FEATURE_TEN_BIT)
            .build();
    try (var sessions = sessions()) {
      sessions.start();
      var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      try (var worker = LoopbackWorker.registrar(sessions).register(channel, WORKER_ID, offer)) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
        var pin = WorkerVerifiedEncoderFixture.libsvtav1();
        var request = av1EncodeRequestBuilder().pinnedEncoder(Optional.of(pin)).build();
        var requirements = VariantRequirements.pinned(request.transcodeDecision(), pin);
        var target = executor.executionTargets(requirements).iterator().next();
        var free = executor.availableSlots(requirements);

        var start = executor.start(request, target);

        assertThat(start).isInstanceOf(TargetedStart.Accepted.class);
        assertThat(executor.availableSlots(requirements)).isEqualTo(free - 1);
        assertThat(worker.nextJobs(1).getFirst().getDecision().getVideo().getSoftwareEncoder())
            .isTrue();
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName(
      "Should refuse a targeted encode for lack of a job slot when the worker runs its only encode")
  void shouldRefuseATargetedEncodeForLackOfAJobSlotWhenTheWorkerRunsItsOnlyEncode()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      try (var worker = LoopbackWorker.registrar(sessions).register(channel, 1)) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
        var h264 = StreamSessionFixture.fullTranscodeDecision("h264");
        var target =
            executor
                .executionTargets(new VariantRequirements(h264, Optional.empty()))
                .iterator()
                .next();
        assertThat(
                executor.start(av1EncodeRequestBuilder().transcodeDecision(h264).build(), target))
            .isInstanceOf(TargetedStart.Accepted.class);

        var second =
            executor.start(av1EncodeRequestBuilder().transcodeDecision(h264).build(), target);

        assertThat(second).isEqualTo(new TargetedStart.Refused(StartRefusal.NO_FREE_JOB_SLOT));
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName(
      "Should refuse an untargeted encode for lack of a job slot when the only worker that can run it runs its only encode")
  void
      shouldRefuseAnUntargetedEncodeForLackOfAJobSlotWhenTheOnlyWorkerThatCanRunItRunsItsOnlyEncode()
          throws Exception {
    var av1WorkerId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    try (var sessions = sessions()) {
      sessions.start();
      var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      var av1Channel = plaintextChannelBuilder(server.port(), av1WorkerId).build();
      try (var _ = LoopbackWorker.registrar(sessions).register(channel, 1);
          var _ =
              LoopbackWorker.registrar(sessions)
                  .register(
                      av1Channel,
                      av1WorkerId,
                      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"))) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
        var h264 = StreamSessionFixture.fullTranscodeDecision("h264");
        executor.start(av1EncodeRequestBuilder().transcodeDecision(h264).build());
        var second = av1EncodeRequestBuilder().transcodeDecision(h264).build();

        assertThatThrownBy(() -> executor.start(second)).isInstanceOf(NoFreeJobSlotException.class);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        av1Channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName(
      "Should fail an untargeted encode without a job slot refusal when no worker can run the encode")
  void shouldFailAnUntargetedEncodeWithoutAJobSlotRefusalWhenNoWorkerCanRunTheEncode()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
      try (var _ = LoopbackWorker.registrar(sessions).register(channel, 1)) {
        var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
        var av1 = av1EncodeRequestBuilder().build();

        assertThatThrownBy(() -> executor.start(av1))
            .isInstanceOf(TranscodeException.class)
            .isNotInstanceOf(NoFreeJobSlotException.class);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  private static TranscodeDecision copyDecision(CompatibleBase base) {
    return StreamSessionFixture.remuxDecisionBuilder()
        .videoSource(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .dynamicRange(VideoPlaybackFactsFixture.rangeWithoutEnhancement(base))
                    .build()))
        .build();
  }

  private static TranscodeDecision h264EncodeWithAudioRenditions() {
    var decision = StreamSessionFixture.fullTranscodeDecision("h264");
    return decision.toBuilder()
        .audioDelivery(
            SessionAudioDelivery.Renditions.builder()
                .defaultTrackStreamIndex(1)
                .renditions(List.of(new AudioRendition(1, decision.audioDecision())))
                .replacementAudioTrackStreamIndexes(List.of())
                .build())
        .build();
  }

  private static Optional<String> chosenEncoder(
      EncoderInventory inventory, TranscodeDecision decision) {
    return inventory.preferredFor(decision).map(encoder -> encoder.backend().encoder());
  }

  private static TranscodeRequest.TranscodeRequestBuilder av1EncodeRequestBuilder() {
    return TranscodeRequest.builder()
        .registration(reg(UUID.randomUUID()))
        .sourcePath(SOURCE_ROOT.resolve("movie.mkv"))
        .transcodeDecision(StreamSessionFixture.fullTranscodeDecision("av1"))
        .encoderPreset(Optional.of(EncoderPreset.FASTER));
  }

  private WorkerSessions sessions() {
    return WorkerSessions.builder()
        .stillRegistered(_ -> true)
        .eventPublisher(new CapturingEventPublisher())
        .configuration(CONFIGURATION)
        .listener(server)
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }
}
