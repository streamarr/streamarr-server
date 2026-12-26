package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.JobAttemptProgressListener;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Status;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.OptionalDouble;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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

  private final MutableClock clock = new MutableClock();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private PausingSegmentStore store;
  private InProcessListener listener;
  private StreamSessionService streaming;
  private SegmentDeliveryCoordinator delivery;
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
            .clock(clock)
            .heldRequests(listener.sessions().heldSegmentRequests())
            .eventPublisher(events)
            .build();
    delivery = rig.coordinator();
    var progress = new JobAttemptProgressListener(rig.lifecycle());
    events.whilePublishing(event -> {
      if (event instanceof JobAttemptProgressedEvent progressed) {
        progress.onJobAttemptProgressed(progressed);
      }
    });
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
            .deliveryCoordinator(delivery)
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  @Test
  @DisplayName(
      "Should start another viewer's job attempt when a viewer stopped while the server still"
          + " stores a media segment for that viewer")
  void shouldStartAnotherViewersJobAttemptWhenAViewerStoppedWhileTheServerStillStoresASegment()
      throws Exception {
    var worker = connectWorker(2);
    var leaving = startPlaying(worker);

    try (var upload = startUploadThatStaysInTheStore(leaving)) {
      BoundedTask.runWithin(BOUND, () -> streaming.endStreamSession(leaving.registration()));
      assertThat(stopsSentTo(worker)).isOne();
      BoundedTask.runWithin(BOUND, () -> startStreamSession(UUID.randomUUID()));

      assertThat(startedJobs(worker)).hasSize(2);
      assertThat(upload.isDone()).as("the store has answered").isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should start the new job attempt at once and still deliver the late media segment when a"
          + " viewer seeks while the server stores that media segment")
  void shouldStartTheNewJobAttemptAndDeliverTheLateSegmentWhenAViewerSeeksDuringItsStorage()
      throws Exception {
    var worker = connectWorker(1);
    var playing = startPlaying(worker);

    try (var upload = startUploadThatStaysInTheStore(playing);
        var _ = startWaitingRequest(playing, 100)) {
      assertThat(startSegments(worker)).containsExactly(0, 100);
      assertThat(upload.isDone()).as("the store has answered").isFalse();

      store.releasePublication();

      assertThat(upload.await(BOUND).getCode()).isEqualTo(Status.Code.OK);
      assertThat(StoredSegments.bytes(request(playing, 0).await(BOUND)))
          .asString()
          .isEqualTo("segment");
    }

    assertThat(startSegments(worker)).as("the late segment needs no job attempt").hasSize(2);
    assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class))
        .extracting(MediaSegmentPublishedEvent::jobAttemptId)
        .containsExactly(fromProto(playing.job().getJobAttemptId()));
    assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class)).hasSize(1);
    assertThat(productionSpeedCount()).isOne();
  }

  @Test
  @DisplayName(
      "Should answer a request that waits for the late media segment when a viewer seeks away and"
          + " back while the server stores it")
  void shouldAnswerAWaitingRequestWithTheLateSegmentWhenAViewerSeeksAwayAndBackDuringItsStorage()
      throws Exception {
    var worker = connectWorker(1);
    var playing = startPlaying(worker);

    try (var upload = startUploadThatStaysInTheStore(playing);
        var _ = startWaitingRequest(playing, 100);
        var back = startWaitingRequest(playing, 0)) {
      assertThat(startSegments(worker)).containsExactly(0, 100, 0);

      store.releasePublication();

      assertThat(StoredSegments.bytes(back.await(BOUND))).asString().isEqualTo("segment");
      assertThat(upload.await(BOUND).getCode()).isEqualTo(Status.Code.OK);
    }
  }

  // The stall threshold is ten seconds. A new job attempt gets the six seconds of its first media
  // segment on top.
  @Test
  @DisplayName(
      "Should keep the startup allowance of the new job attempt when the media segment of an"
          + " earlier one is stored after the viewer sought away and back")
  void shouldKeepTheStartupAllowanceOfTheNewJobAttemptWhenAnEarlierOnesSegmentIsStoredLate()
      throws Exception {
    var worker = connectWorker(1);
    var playing = startPlaying(worker);

    try (var upload = startUploadThatStaysInTheStore(playing);
        var _ = startWaitingRequest(playing, 100);
        var back = startWaitingRequest(playing, 0)) {
      reportStarted(worker, startedJobs(worker).getLast());
      clock.advance(Duration.ofSeconds(5));
      store.releasePublication();
      assertThat(upload.await(BOUND).getCode()).isEqualTo(Status.Code.OK);
      assertThat(StoredSegments.bytes(back.await(BOUND))).asString().isEqualTo("segment");
    }

    try (var _ = startWaitingRequest(playing, 1)) {
      clock.advance(Duration.ofSeconds(15));
      try (var _ = startWaitingRequest(playing, 2)) {
        assertThat(startSegments(worker)).containsExactly(0, 100, 0);
      }

      clock.advance(Duration.ofSeconds(1));
      try (var _ = startWaitingRequest(playing, 3)) {
        assertThat(startSegments(worker)).containsExactly(0, 100, 0, 1);
      }
    }
  }

  @Test
  @DisplayName(
      "Should count no mismatch when a viewer seeks while the server compares an initialization"
          + " segment that differs from the variant's first one")
  void shouldCountNoMismatchWhenAViewerSeeksWhileTheServerComparesADifferingInitializationSegment()
      throws Exception {
    var worker = connectWorker(1);
    var playing = startPlaying(worker);
    storeAnotherInitializationSegment(playing);
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);

    try (var upload = startUpload(playing, SegmentNames.INITIALIZATION_SEGMENT_NAME)) {
      store.awaitPausedPublication();
      try (var _ = startWaitingRequest(playing, 100)) {
        store.releasePublication();

        assertThat(upload.await(BOUND).getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
      }
    }

    assertThat(InitializationSegmentMismatchMetric.count(meters)).isZero();
    assertThat(stopsSentTo(worker)).isOne();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationPause.class)
  @DisplayName(
      "Should keep no file and tell nobody when a stream session ends while the server stores its"
          + " media segment")
  void shouldKeepNoFileAndTellNobodyWhenAStreamSessionEndsWhileTheServerStoresItsMediaSegment(
      PublicationPause pause) throws Exception {
    var ending = startPlaying(connectWorker(1));
    store.pauseNextPublication(pause);

    try (var upload = startUpload(ending)) {
      store.awaitPausedPublication();
      BoundedTask.runWithin(BOUND, () -> streaming.endStreamSession(ending.registration()));

      assertThatNobodyHearsOfTheSegmentOf(ending, upload);
      assertThat(productionSpeedCount()).isZero();
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationPause.class)
  @DisplayName(
      "Should keep no file and tell nobody when a stream session ends while the server stores a"
          + " media segment of a worker that disconnected")
  void shouldKeepNoFileAndTellNobodyWhenAStreamSessionEndsDuringADisconnectedWorkersUpload(
      PublicationPause pause) throws Exception {
    var ending = startPlaying(connectWorker(1));
    store.pauseNextPublication(pause);

    try (var upload = startUpload(ending)) {
      store.awaitPausedPublication();
      ending.worker().disconnect();
      streaming.endStreamSession(ending.registration());

      assertThatNobodyHearsOfTheSegmentOf(ending, upload);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationPause.class)
  @DisplayName(
      "Should store only the restart's media segment when a stream session starts again while the"
          + " server stores a media segment of its earlier start")
  void shouldStoreOnlyTheRestartsSegmentWhenAStreamSessionStartsAgainDuringAnEarlierUpload(
      PublicationPause pause) throws Exception {
    var worker = connectWorker(1);
    var ended = startPlaying(worker);
    store.pauseNextPublication(pause);

    try (var upload = startUpload(ended)) {
      store.awaitPausedPublication();
      BoundedTask.runWithin(BOUND, () -> streaming.endStreamSession(ended.registration()));
      var restarted = startPlaying(worker, ended.registration().streamSessionId());
      try (var waiting = startWaitingRequest(restarted, 0)) {
        store.releasePublication();
        assertThat(upload.await(BOUND).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(StreamSessionFolders.in(segmentFolder)).isEmpty();

        assertThat(startUpload(restarted).await(BOUND).getCode()).isEqualTo(Status.Code.OK);

        assertThat(StoredSegments.bytes(waiting.await(BOUND))).asString().isEqualTo("segment");
      }
    }

    assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class))
        .extracting(MediaSegmentStoredEvent::registration)
        .doesNotContain(ended.registration())
        .hasSize(1);
  }

  @Test
  @DisplayName(
      "Should send one stop and count no failure when a worker reports a failure while its job"
          + " attempt is being stopped and its media segment stored")
  void shouldSendOneStopAndCountNoFailureWhenAFailureReportMeetsTheStopDuringAnUpload()
      throws Exception {
    var stream = new ParkedWorkerStream(EstablishWorkerSessionResponse::hasStopVariant);
    var worker = ReportingWorker.connect(listener, workerWithSlots(1), stream);
    var ending = startPlaying(worker);

    try (var _ = startUploadThatStaysInTheStore(ending);
        var end = BoundedTask.start(() -> streaming.endStreamSession(ending.registration()))) {
      stream.awaitParked(BOUND);
      try (var report = BoundedTask.start(() -> worker.reportFailed(outputMismatch(ending)))) {
        await().atMost(BOUND).until(report::isBlockedOnAMonitor);
        stream.release();

        end.await(BOUND);
        report.await(BOUND);
      } finally {
        stream.release();
      }
    }

    assertThat(stopsSentTo(worker)).isOne();
    assertThat(countedFailures()).isZero();
  }

  @Test
  @DisplayName(
      "Should count one failure and send no stop when a stream session ends while the server"
          + " announces the failure and stores a media segment of the same job attempt")
  void shouldCountOneFailureAndSendNoStopWhenTheEndMeetsAFailureReportDuringAnUpload()
      throws Exception {
    var worker = connectWorker(1);
    var ending = startPlaying(worker);
    events.whilePublishing(event -> {
      if (event instanceof TerminalTranscodeFailureEvent) {
        streaming.endStreamSession(ending.registration());
      }
    });

    try (var _ = startUploadThatStaysInTheStore(ending)) {
      BoundedTask.runWithin(BOUND, () -> worker.reportFailed(outputMismatch(ending)));
    }

    assertThat(streaming.findSession(ending.registration())).isEmpty();
    assertThat(stopsSentTo(worker)).isZero();
    assertThat(countedFailures()).isOne();
  }

  // A request that waits from now on would wake if the server announced the media segment.
  private void assertThatNobodyHearsOfTheSegmentOf(Playing ended, BoundedTask<Status> upload)
      throws Exception {
    var heldRequests = listener.sessions().heldSegmentRequests();
    try (var wake = heldRequests.nextWake(ended.registration(), ended.variantLabel())) {
      store.releasePublication();

      var refusal = upload.await(BOUND);
      assertThat(refusal.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(refusal.getDescription())
          .isEqualTo("Stream session ended before the segment was stored");
      assertThat(segmentFolder).isEmptyDirectory();
      assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class)).isEmpty();
      assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class)).isEmpty();
      assertThat(wake.await(Duration.ZERO)).as("a request woke").isFalse();
    }
  }

  // A stream session whose first job attempt runs on the worker.
  private record Playing(
      ReportingWorker worker, StreamSessionRegistration registration, VariantJob job) {

    private String variantLabel() {
      return job.getVariant().getVariantLabel();
    }

    private String storedName(String segmentName) {
      return SegmentNames.storedSegmentName(variantLabel(), segmentName);
    }
  }

  private Playing startPlaying(ReportingWorker worker) {
    return startPlaying(worker, UUID.randomUUID());
  }

  private Playing startPlaying(ReportingWorker worker, UUID streamSessionId) {
    var registration = startStreamSession(streamSessionId).getRegistration();
    var job = startedJobs(worker).getLast();
    reportStarted(worker, job);
    return new Playing(worker, registration, job);
  }

  private static void reportStarted(ReportingWorker worker, VariantJob job) {
    worker.reportStarted(
        JobAttemptStarted.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setEncoderBackend(SOFTWARE_ENCODER.getBackend())
            .build());
  }

  private StreamSession startStreamSession(UUID streamSessionId) {
    return accepted(
        streaming.createSession(
            createStreamSessionCommandBuilder(mediaFile.getId(), UUID.randomUUID())
                .registration(StreamSessionRegistration.forStartOf(streamSessionId))
                .build()));
  }

  private BoundedTask<Status> startUploadThatStaysInTheStore(Playing playing) throws Exception {
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var upload = startUpload(playing);
    store.awaitPausedPublication();
    return upload;
  }

  // The bytes differ from those that the fake worker uploads.
  private void storeAnotherInitializationSegment(Playing playing) {
    var name = playing.storedName(SegmentNames.INITIALIZATION_SEGMENT_NAME);
    try (var prepared = store.prepareSegment(playing.registration(), name)) {
      prepared.append(ByteBuffer.wrap("another encoder's parameters".getBytes()));
      assertThat(prepared.publish()).isEqualTo(SegmentPublication.PUBLISHED);
    }
  }

  private static BoundedTask<Status> startUpload(Playing playing) {
    return startUpload(playing, SegmentNames.mediaSegmentName(0));
  }

  private static BoundedTask<Status> startUpload(Playing playing, String segmentName) {
    var worker = playing.worker();
    var segment =
        worker
            .segmentOf(playing.job(), segmentName)
            .setMediaDuration(protoSeconds(6))
            .setProductionTime(protoSeconds(2));
    return BoundedTask.start(() -> worker.upload(segment));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration protoSeconds(long seconds) {
    return com.google.protobuf.Duration.newBuilder().setSeconds(seconds).build();
  }

  private BoundedTask<SegmentDelivery> startWaitingRequest(Playing playing, int segmentIndex) {
    var request = request(playing, segmentIndex);
    await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
    return request;
  }

  private BoundedTask<SegmentDelivery> request(Playing playing, int segmentIndex) {
    var segment = playing.storedName(SegmentNames.mediaSegmentName(segmentIndex));
    return BoundedTask.start(
        () -> delivery.deliver(playing.registration(), playing.variantLabel(), segment));
  }

  private ReportingWorker connectWorker(int slots) {
    return ReportingWorker.connect(listener, workerWithSlots(slots));
  }

  private static WorkerRegistration workerWithSlots(int slots) {
    return registration(UUID.randomUUID(), SOFTWARE_ENCODER).toBuilder()
        .setAvailableSlots(slots)
        .build();
  }

  private static JobAttemptFailed outputMismatch(Playing playing) {
    return JobAttemptFailed.newBuilder()
        .setJobAttemptId(playing.job().getJobAttemptId())
        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)
        .build();
  }

  private static List<VariantJob> startedJobs(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(EstablishWorkerSessionResponse::hasStartVariant)
        .map(command -> command.getStartVariant().getJob())
        .toList();
  }

  private static List<Integer> startSegments(ReportingWorker worker) {
    return startedJobs(worker).stream()
        .map(job -> job.getExecution().getStartSequenceNumber())
        .toList();
  }

  private static long stopsSentTo(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(EstablishWorkerSessionResponse::hasStopVariant)
        .count();
  }

  private double countedFailures() {
    return meters.find("streamarr.streaming.terminal_job_attempt_failures").counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private long productionSpeedCount() {
    return meters.get("streamarr.streaming.production_speed").summary().count();
  }
}
