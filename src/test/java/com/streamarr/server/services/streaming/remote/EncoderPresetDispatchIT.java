package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.ServerSettingsTestSupport.resetServerSettings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.transcode.v1.EncoderPreset;
import com.streamarr.transcode.v1.VariantSpec;
import io.grpc.ManagedChannel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Creates stream sessions whose encoder preset comes from the setting in PostgreSQL, and drives
 * their job attempts through a real worker session to a loopback worker (ADR 0098).
 */
@Tag("IntegrationTest")
@DisplayName("Encoder Preset Dispatch Integration Tests")
class EncoderPresetDispatchIT extends AbstractIntegrationTest {

  private static final Path SOURCE_ROOT = Path.of("/media");

  @Autowired private ServerSettingsService serverSettingsService;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private DSLContext dsl;

  private AuthTestSupport.TestIdentity serverAdmin;
  private WorkerSessionServer server;
  private WorkerSessions sessions;
  private ManagedChannel channel;
  private LoopbackWorker worker;
  private ProducerLifecycleService lifecycle;
  private StreamSessionService streamingService;
  private MediaFile mediaFile;

  @BeforeEach
  void setUp() throws Exception {
    serverAdmin = authTestSupport.createAdminIdentity();
    var segmentStore = new FakeSegmentStore();
    var configuration = serverConfigurationBuilder().build();
    server = new WorkerSessionServer(configuration);
    sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(segmentStore)
            .meterRegistry(new SimpleMeterRegistry())
            .build();
    sessions.start();
    channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
    worker = LoopbackWorker.registrar(sessions).register(channel);
    var properties =
        StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
    var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
    var registry = new FakeRuntimeStreamSessionRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(sessions.heldSegmentRequests())
            .build();
    lifecycle = rig.lifecycle();
    var mediaFiles = new FakeMediaFileRepository();
    mediaFile =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/feature.mkv")
                .filename("feature.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    var probeResults = new FakeMediaFileContainerInfoRepository();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .framerate(OptionalDouble.of(23.976))
            .bitrate(8_000_000L)
            .build());
    streamingService =
        streamSessionServiceBuilder()
            .meterRegistry(new SimpleMeterRegistry())
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(executor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
            .transcodeDecisionService(
                new TranscodeDecisionService(properties, new SimpleMeterRegistry()))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(lifecycle)
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .serverSettings(serverSettingsService)
            .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (worker != null) {
      worker.close();
    }

    if (channel != null) {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    if (sessions != null) {
      sessions.close();
    }

    resetServerSettings(dsl);
    if (serverAdmin != null) {
      authTestSupport.deleteIdentity(serverAdmin);
    }
  }

  @Test
  @DisplayName(
      "Should send the preset set when the stream session started to a replacement attempt when a"
          + " ServerAdmin changes the setting afterwards")
  void shouldSendTheStartPresetToAReplacementAttemptWhenTheSettingChangesAfterwards()
      throws Exception {
    var session = sessionStartedAtSlow();
    var firstJob = worker.nextJobs(1).getFirst();
    var variantLabel = firstJob.getVariant().getVariantLabel();
    changePresetTo("MEDIUM");

    worker.reportFailed(firstJob);
    await()
        .atMost(Duration.ofSeconds(5))
        .until(() -> !sessions.isRunning(session.getRegistration(), variantLabel));
    lifecycle
        .recoverResolved(
            earliestArrivingSegmentRequestBuilder()
                .registration(session.getRegistration())
                .variantLabel(variantLabel)
                .segmentName(variantLabel + "/segment2.m4s")
                .build())
        .result();

    var replacement = worker.nextJobs(1).getFirst();
    assertThat(firstJob.getVariant().getEncoderPreset())
        .isEqualTo(EncoderPreset.ENCODER_PRESET_SLOW);
    assertThat(replacement.getJobAttemptId()).isNotEqualTo(firstJob.getJobAttemptId());
    assertThat(replacement.getVariant())
        .extracting(VariantSpec::getVariantLabel, VariantSpec::getEncoderPreset)
        .containsExactly(variantLabel, EncoderPreset.ENCODER_PRESET_SLOW);
  }

  @Test
  @DisplayName(
      "Should send the preset set when the stream session started to a variant that starts later"
          + " when a ServerAdmin changes the setting afterwards")
  void shouldSendTheStartPresetToAVariantThatStartsLaterWhenTheSettingChangesAfterwards()
      throws Exception {
    var session = sessionStartedAtSlow();
    var firstJob = worker.nextJobs(1).getFirst();
    var laterLabel = session.getVariants().getLast().label();
    changePresetTo("MEDIUM");

    lifecycle.prepareRequestedVariant(
        session.getRegistration(), laterLabel, laterLabel + "/segment2.m4s");

    var later = worker.nextJobs(1).getFirst();
    assertThat(firstJob.getVariant().getVariantLabel()).isNotEqualTo(laterLabel);
    assertThat(later.getVariant())
        .extracting(VariantSpec::getVariantLabel, VariantSpec::getEncoderPreset)
        .containsExactly(laterLabel, EncoderPreset.ENCODER_PRESET_SLOW);
  }

  private StreamSession sessionStartedAtSlow() {
    changePresetTo("SLOW");
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();
    return accepted(
        streamingService.createSession(
            createStreamSessionCommand(mediaFile.getId(), UUID.randomUUID(), options)));
  }

  private void changePresetTo(String preset) {
    accepted(
        serverSettingsService.changeEncoderPreset(authTestSupport.identityOf(serverAdmin), preset));
  }
}
