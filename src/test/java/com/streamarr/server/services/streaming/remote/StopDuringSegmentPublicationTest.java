package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.OptionalDouble;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Stop During Segment Publication Tests")
class StopDuringSegmentPublicationTest {

  private static final WorkerVerifiedVideoEncoder SOFTWARE_ENCODER =
      softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264");

  // Well inside the five seconds for which the store holds a publication.
  private static final Duration BOUND = Duration.ofSeconds(2);

  @TempDir private Path segmentFolder;

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private PausingSegmentStore store;
  private InProcessListener listener;
  private StreamSessionService streaming;
  private MediaFile mediaFile;

  @BeforeEach
  void setUp() {
    store = new PausingSegmentStore(new LocalSegmentStore(segmentFolder));
    listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .segmentStore(store)
                .stillRegistered(streamSessions::isRegistered)
                .meterRegistry(meters)
                .eventPublisher(events));
    var properties =
        StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
    var transcodeExecutor =
        new RemoteTranscodeExecutor(listener.sessions(), SOURCE_NAMESPACE_ID, Path.of("/media"));
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(streamSessions)
            .heldRequests(listener.sessions().heldSegmentRequests())
            .eventPublisher(events)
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
    var probeResults = new FakeMediaFileContainerInfoRepository();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .framerate(OptionalDouble.of(23.976))
            .bitrate(8_000_000L)
            .build());
    streaming =
        streamSessionServiceBuilder()
            .meterRegistry(meters)
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(transcodeExecutor)
            .segmentStore(store)
            .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(streamSessions)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationPause.class)
  @DisplayName(
      "Should keep no file and tell nobody when a stream session ends while the server stores a"
          + " media segment of a worker that disconnected")
  void shouldKeepNoFileAndTellNobodyWhenAStreamSessionEndsDuringADisconnectedWorkersUpload(
      PublicationPause pause) throws Exception {
    var worker = connectWorker(1);
    var ending = startStreamSession();
    var job = startedJobs(worker).getFirst();
    reportStarted(worker, job);
    store.pauseNextPublication(pause);

    try (var upload = startUpload(worker, job)) {
      store.awaitPausedPublication();
      worker.disconnect();
      streaming.endStreamSession(ending.getRegistration());

      assertThatNobodyHearsOfTheSegmentOf(job, ending.getRegistration(), upload);
    }
  }

  // A request that waits from now on would wake if the server announced the media segment.
  private void assertThatNobodyHearsOfTheSegmentOf(
      VariantJob job, StreamSessionRegistration ended, BoundedTask<Status> upload)
      throws Exception {
    var heldRequests = listener.sessions().heldSegmentRequests();
    try (var wake = heldRequests.nextWake(ended, job.getVariant().getVariantLabel())) {
      store.releasePublication();

      assertThat(upload.await(BOUND).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(segmentFolder).isEmptyDirectory();
      assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class)).isEmpty();
      assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class)).isEmpty();
      assertThat(wake.await(Duration.ZERO)).as("a request woke").isFalse();
    }
  }

  private static BoundedTask<Status> startUpload(ReportingWorker worker, VariantJob job) {
    return BoundedTask.start(() -> worker.upload(worker.segmentOf(job, "segment0.m4s")));
  }

  private ReportingWorker connectWorker(int slots) {
    return ReportingWorker.connect(
        listener,
        registration(UUID.randomUUID(), SOFTWARE_ENCODER).toBuilder()
            .setAvailableSlots(slots)
            .build());
  }

  private StreamSession startStreamSession() {
    return accepted(
        streaming.createSession(
            createStreamSessionCommandBuilder(mediaFile.getId(), UUID.randomUUID()).build()));
  }

  private static List<VariantJob> startedJobs(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(EstablishWorkerSessionResponse::hasStartVariant)
        .map(command -> command.getStartVariant().getJob())
        .toList();
  }

  private static void reportStarted(ReportingWorker worker, VariantJob job) {
    worker.reportStarted(
        JobAttemptStarted.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setEncoderBackend(SOFTWARE_ENCODER.getBackend())
            .build());
  }
}
