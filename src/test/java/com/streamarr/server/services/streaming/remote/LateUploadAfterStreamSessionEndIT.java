package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ends a stream session while one of its uploads is storing a media segment. */
@Tag("IntegrationTest")
@DisplayName("Late Upload After Stream Session End Integration Tests")
class LateUploadAfterStreamSessionEndIT {

  private static final Path SOURCE_ROOT = Path.of("/media");
  private static final Duration LIMIT = Duration.ofSeconds(5);
  private static final int JOB_SLOTS = 8;

  @TempDir private Path segmentFolder;

  private PausingSegmentStore segmentStore;
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeMediaFileContainerInfoRepository probeResults =
      new FakeMediaFileContainerInfoRepository();
  private final List<ManagedChannel> channels = new ArrayList<>();
  private final List<LoopbackWorker> workers = new ArrayList<>();
  private WorkerSessionServer server;
  private WorkerSessions sessions;
  private RemoteTranscodeExecutor transcodeExecutor;
  private StreamSessionService streamingService;
  private MediaFile mediaFile;

  @BeforeEach
  void setUp() throws Exception {
    segmentStore = new PausingSegmentStore(new LocalSegmentStore(segmentFolder));
    var configuration = serverConfigurationBuilder().build();
    server = new WorkerSessionServer(configuration);
    sessions =
        WorkerSessions.builder()
            .stillRegistered(registry::isRegistered)
            .eventPublisher(_ -> {})
            .configuration(configuration)
            .listener(server)
            .segmentStore(segmentStore)
            .meterRegistry(new SimpleMeterRegistry())
            .build();
    sessions.start();

    var properties =
        StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
    transcodeExecutor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(sessions.heldSegmentRequests())
            .build();

    var mediaFiles = new FakeMediaFileRepository();
    mediaFile =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/feature.mkv")
                .filename("feature.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    probeResults.setDefaultProbe(encodedProbe());
    streamingService =
        streamSessionServiceBuilder()
            .meterRegistry(new SimpleMeterRegistry())
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
            .transcodeDecisionService(
                new TranscodeDecisionService(properties, new SimpleMeterRegistry()))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    for (var worker : workers) {
      worker.close();
    }

    for (var channel : channels) {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    if (sessions != null) {
      sessions.close();
    }
  }

  @Test
  @DisplayName(
      "Should leave no stream session's folder when a disconnected worker's upload finishes"
          + " after the stream session ended")
  void shouldLeaveNoFolderWhenADisconnectedWorkersUploadFinishesAfterTheStreamSessionEnded()
      throws Exception {
    var sessionId = UUID.randomUUID();
    var upload = holdUploadOfADisconnectedWorker(sessionId);
    streamingService.endStreamSession(registry.registrationOf(sessionId));

    segmentStore.releasePublication();

    assertThat(statusOf(upload)).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(StreamSessionFolders.in(segmentFolder)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should store only the restarted stream session's upload when a disconnected worker's upload"
          + " finishes after the restart")
  void shouldStoreOnlyTheRestartedSessionsUploadWhenADisconnectedWorkersUploadFinishesAfterIt()
      throws Exception {
    var sessionId = UUID.randomUUID();
    var lateUpload = holdUploadOfADisconnectedWorker(sessionId);
    streamingService.endStreamSession(registry.registrationOf(sessionId));
    var worker = registerWorker(UUID.randomUUID());
    startStreamSession(sessionId);
    var job = startedJob(worker);

    segmentStore.releasePublication();

    assertThat(statusOf(lateUpload)).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(StreamSessionFolders.in(segmentFolder)).isEmpty();
    worker.uploadMediaSegment(job, 0).get(LIMIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(segmentStore.segmentExists(registry.registrationOf(sessionId), storedName(job)))
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should refuse a connected worker's upload and leave no stream session's folder when it"
          + " finishes while the stream session ends")
  void shouldRefuseAConnectedWorkersUploadAndLeaveNoFolderWhenItFinishesWhileTheSessionEnds()
      throws Exception {
    var sessionId = UUID.randomUUID();
    var worker = registerWorker(WORKER_ID);
    startStreamSession(sessionId);
    var upload = holdUpload(worker, startedJob(worker));

    try (var end =
        BoundedTask.start(
            () -> streamingService.endStreamSession(registry.registrationOf(sessionId)))) {
      await().atMost(LIMIT).until(() -> streamingService.findSession(sessionId).isEmpty());
      segmentStore.releasePublication();
      end.await(LIMIT);
    }

    assertThat(statusOf(upload)).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(StreamSessionFolders.in(segmentFolder)).isEmpty();
  }

  // The worker disconnects while the server is about to move its complete upload into place.
  private CompletableFuture<UploadSegmentResponse> holdUploadOfADisconnectedWorker(UUID sessionId)
      throws InterruptedException {
    var worker = registerWorker(WORKER_ID);
    startStreamSession(sessionId);
    var job = startedJob(worker);
    var upload = holdUpload(worker, job);
    worker.close();
    await()
        .atMost(LIMIT)
        .until(() ->
            !transcodeExecutor.isRunning(
                registry.registrationOf(sessionId), job.getVariant().getVariantLabel()));
    return upload;
  }

  private CompletableFuture<UploadSegmentResponse> holdUpload(LoopbackWorker worker, VariantJob job)
      throws InterruptedException {
    segmentStore.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var upload = worker.uploadMediaSegment(job, 0);
    segmentStore.awaitPausedPublication();
    return upload;
  }

  private static VariantJob startedJob(LoopbackWorker worker) throws InterruptedException {
    var job = worker.nextJobs(1).getFirst();
    worker.reportStarted(job);
    return job;
  }

  private static String storedName(VariantJob job) {
    return SegmentNames.storedSegmentName(
        job.getVariant().getVariantLabel(), SegmentNames.mediaSegmentName(0));
  }

  private static Status.Code statusOf(CompletableFuture<UploadSegmentResponse> upload)
      throws Exception {
    return upload
        .handle((_, failure) ->
            failure == null ? Status.Code.OK : Status.fromThrowable(failure).getCode())
        .get(LIMIT.toSeconds(), TimeUnit.SECONDS);
  }

  private void startStreamSession(UUID sessionId) {
    accepted(
        streamingService.createSession(
            createStreamSessionCommandBuilder(mediaFile.getId(), UUID.randomUUID())
                .registration(StreamSessionRegistration.forStartOf(sessionId))
                .build()));
  }

  private LoopbackWorker registerWorker(UUID workerId) throws InterruptedException {
    var channel = plaintextChannelBuilder(server.port(), workerId).build();
    channels.add(channel);
    var worker = LoopbackWorker.registrar(sessions).register(channel, workerId, JOB_SLOTS);
    workers.add(worker);
    return worker;
  }

  // An HEVC source that every variant encodes.
  private static MediaProbe encodedProbe() {
    return defaultProbeBuilder()
        .videoCodec("hevc")
        .framerate(OptionalDouble.of(23.976))
        .bitrate(8_000_000L)
        .build();
  }
}
