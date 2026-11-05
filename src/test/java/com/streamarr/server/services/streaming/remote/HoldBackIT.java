package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.protocol.ProtoUuid;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.HeldBackJobAttempt;
import com.streamarr.transcode.v1.HoldBackCommand;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.ManagedChannel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Plays a stream session on a loopback worker over a real worker session while its attempt stores
 * media far ahead, and reads which attempts the server holds back (ADR 0099): with 6 s segments,
 * one is held past 60 s of its own media ahead of its viewer and released at 30 s.
 */
@Tag("IntegrationTest")
@DisplayName("Hold-Back Integration Tests")
class HoldBackIT {

  private static final Path SOURCE_ROOT = Path.of("/media");
  private static final Duration REQUEST_LIMIT = Duration.ofSeconds(5);

  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  // The worker session server publishes through it; playback reads the same store directly.
  private final PausingSegmentStore publications = new PausingSegmentStore(segmentStore);
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeMediaFileContainerInfoRepository probeResults =
      new FakeMediaFileContainerInfoRepository();
  private final List<ManagedChannel> channels = new ArrayList<>();
  private final List<LoopbackWorker> workers = new ArrayList<>();
  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
  private final AdvanceableSystemClock clock = new AdvanceableSystemClock();
  private WorkerSessionServer server;
  private WorkerSessions sessions;
  private volatile MediaSegmentPublicationListener publicationListener;
  private volatile OptionalInt delayedSegment = OptionalInt.empty();
  private final CompletableFuture<MediaSegmentPublishedEvent> delayedEvent =
      new CompletableFuture<>();
  private ProducerLifecycleService lifecycle;
  private StreamSessionService streamingService;
  private SegmentDeliveryCoordinator coordinator;
  private MediaFile mediaFile;

  @BeforeEach
  void setUp() throws Exception {
    var configuration = serverConfigurationBuilder().build();
    server = new WorkerSessionServer(configuration);
    sessions =
        WorkerSessions.builder()
            .eventPublisher(this::forwardPublication)
            .configuration(configuration)
            .listener(server)
            .segmentStore(publications)
            .meterRegistry(new SimpleMeterRegistry())
            .build();
    sessions.start();

    var properties =
        StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
    var transcodeExecutor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, SOURCE_ROOT);
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(sessions.heldSegmentRequests())
            .clock(clock)
            .jobAttemptPauserClock(clock)
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    publicationListener = rig.mediaSegmentPublications();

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
            .producerLifecycle(lifecycle)
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .uploadBudget(UploadBudgetFixture.OFF)
            .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    publications.releasePublication();
    for (var request : requests) {
      request.close();
    }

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
      "Should hold back a job attempt that runs more than the high-water mark ahead of its"
          + " viewer's reported position, and release it at the low-water mark without starting"
          + " another job attempt")
  void
      shouldHoldBackAJobAttemptThatRunsMoreThanTheHighWaterMarkAheadOfItsViewersReportedPositionAndReleaseItAtTheLowWaterMarkWithoutStartingAnotherJobAttempt()
          throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 0, PlaybackState.PLAYING);
    upload(playing, 1, 11);
    var held = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);
    // 36 s in, segment 6 plays, and the job attempt's own media from segment 7 lasts 30 s.
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 36, PlaybackState.PLAYING);
    assertThat(request(playing.sessionId(), segmentName(1)).await(REQUEST_LIMIT))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var released = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    // The first hold comes with segment 11: at segment 10 the lead equals the high-water mark, and
    // a hold then would release after 30 s.
    assertThat(held.getLast().getHoldBack().getHold().getJobAttemptsList())
        .containsExactly(heldBack(playing.job(), Duration.ofSeconds(36)));
    assertThat(released.getLast().getHoldBack().getActionCase())
        .isEqualTo(HoldBackCommand.ActionCase.RELEASE);
    assertThat(released).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(attemptOf(playing)).isEqualTo(playing.job().getJobAttemptId());
  }

  @Test
  @DisplayName(
      "Should measure the lead from the highest requested media segment when the viewer has sent"
          + " no timeline report")
  void shouldMeasureTheLeadFromTheHighestRequestedMediaSegmentWhenTheViewerHasSentNoTimelineReport()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    upload(playing, 1, 11);
    var held = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    assertThat(request(playing.sessionId(), segmentName(6)).await(REQUEST_LIMIT))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var released = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    assertThat(held.getLast().getHoldBack().getHold().getJobAttemptsList())
        .containsExactly(heldBack(playing.job(), Duration.ofSeconds(36)));
    assertThat(released.getLast().getHoldBack().getActionCase())
        .isEqualTo(HoldBackCommand.ActionCase.RELEASE);
  }

  @Test
  @DisplayName(
      "Should release a held-back job attempt as soon as its player's request waits on a segment"
          + " that it has not produced")
  void
      shouldReleaseAHeldBackJobAttemptAsSoonAsItsPlayersRequestWaitsOnASegmentThatItHasNotProduced()
          throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    upload(playing, 1, 11);
    worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    var waiting = request(playing.sessionId(), segmentName(12));
    var released = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    assertThat(released.getLast().getHoldBack().getActionCase())
        .isEqualTo(HoldBackCommand.ActionCase.RELEASE);
    assertThat(released).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    upload(playing, 12, 12);
    assertThat(waiting.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should deliver a stored media segment whose request releases a hold while another upload of"
          + " the same worker is being published and a stop waits for that worker")
  void shouldDeliverAStoredMediaSegmentWhoseRequestReleasesAHoldWhileAnotherUploadIsBeingPublished()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 0, PlaybackState.PAUSED);
    upload(playing, 1, 11);
    worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    assertSegmentSixArrivesAndReleasesTheHoldWhileAPublicationAndAStopWait(playing);
  }

  @Test
  @DisplayName(
      "Should deliver a stored media segment of a job attempt that is held back and yields to a"
          + " seek while another upload of the same worker is being published and a stop waits"
          + " for that worker")
  void shouldDeliverAStoredMediaSegmentOfAJobAttemptThatIsHeldBackAndYieldsToASeek()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 0, PlaybackState.PAUSED);
    upload(playing, 1, 11);
    worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);
    var seeking = startPlaying(worker);
    request(seeking.sessionId(), segmentName(100));
    nextStart(seeking);
    var yielded = worker.responsesThrough(EstablishWorkerSessionResponse::hasYieldToSeek);
    assertThat(yielded.getLast().getYieldToSeek().getPause().getJobAttemptIdsList())
        .contains(playing.job().getJobAttemptId());

    assertSegmentSixArrivesAndReleasesTheHoldWhileAPublicationAndAStopWait(playing);
  }

  @Test
  @DisplayName(
      "Should hold a job attempt back again once its release time passes while its viewer stays"
          + " paused")
  void shouldHoldAJobAttemptBackAgainOnceItsReleaseTimePassesWhileItsViewerStaysPaused()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 0, PlaybackState.PAUSED);
    upload(playing, 1, 11);
    worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    // The worker resumed the job attempt at its release time, and it stored its next segment.
    clock.advance(Duration.ofSeconds(37));
    upload(playing, 12, 12);
    var released = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);
    var renewed = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    // The worker ignores a listing of a job attempt whose hold ended at its release time until a
    // command leaves it out, since the listing may have been sent before that time.
    assertThat(released.getLast().getHoldBack().getActionCase())
        .isEqualTo(HoldBackCommand.ActionCase.RELEASE);
    assertThat(renewed.getLast().getHoldBack().getHold().getJobAttemptsList())
        .containsExactly(heldBack(playing.job(), Duration.ofSeconds(42)));
  }

  @Test
  @DisplayName(
      "Should start no other job attempt when its player's request waits on it long after the"
          + " worker released its hold")
  void shouldStartNoOtherJobAttemptWhenItsPlayersRequestWaitsOnItLongAfterTheWorkerReleasedItsHold()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 0, PlaybackState.PAUSED);
    upload(playing, 1, 11);
    worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    // The hold released after 36 s; 48 s in, nothing stored for longer than the 10 s stall
    // threshold, yet the job attempt stored nothing because it was held.
    clock.advance(Duration.ofSeconds(48));
    registry.updatePlaybackState(
        registry.registrationOf(playing.sessionId()), 0, PlaybackState.PLAYING);
    var waiting = request(playing.sessionId(), segmentName(12));
    await().atMost(REQUEST_LIMIT).until(waiting::isAwaitingALatchWithDeadline);
    upload(playing, 12, 12);
    assertThat(waiting.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
    lifecycle.suspendIfLastAccessedBefore(
        registry.registrationOf(playing.sessionId()), Instant.MAX);
    var sent = worker.responsesThrough(EstablishWorkerSessionResponse::hasStopVariant);

    assertThat(sent).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(sent.getLast().getStopVariant().getJobAttemptId())
        .isEqualTo(playing.job().getJobAttemptId());
  }

  @Test
  @DisplayName(
      "Should hold back no stream copy whose lead does not cover a long merged segment beyond the"
          + " one that it produces next")
  void shouldHoldBackNoStreamCopyWhoseLeadDoesNotCoverALongMergedSegmentBeyondItsNextOne()
      throws Exception {
    var worker = registerWorker();
    // Without a measurement, the 162 s merged segment's estimate is twice the 3,000,000 bit/s
    // container bitrate over its duration: 121,500,000 bytes, within the 128 MiB segment cap, so
    // the first variant copies (ADR 0037).
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .keyframes(keyframesWithAMergedSegmentFrom78Seconds())
            .bitrate(3_000_000L)
            .build());
    var copying = startPlayingTheFirstVariant(worker);
    registry.updatePlaybackState(
        registry.registrationOf(copying.sessionId()), 0, PlaybackState.PAUSED);

    // Segments 1 to 11 hold 66 s; segment 12 lasts 6 s, and segment 13 runs from 78 s to 240 s.
    upload(copying, 1, 11);
    lifecycle.suspendIfLastAccessedBefore(
        registry.registrationOf(copying.sessionId()), Instant.MAX);
    var sent = worker.responsesThrough(EstablishWorkerSessionResponse::hasStopVariant);

    assertThat(sent)
        .noneMatch(response -> response.hasHoldBack() && response.getHoldBack().hasHold());
  }

  @Test
  @DisplayName(
      "Should end the hold of a job attempt when its idle stream session is suspended, as the"
          + " session reaper does")
  void shouldEndTheHoldOfAJobAttemptWhenItsIdleStreamSessionIsSuspended() throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    var lastAccess = registry.findById(playing.sessionId()).orElseThrow().getLastAccessedAt();
    upload(playing, 1, 11);
    worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);
    assertThat(registry.findById(playing.sessionId()).orElseThrow().getLastAccessedAt())
        .as("a hold leaves the stream session idle")
        .isEqualTo(lastAccess);

    lifecycle.suspendIfLastAccessedBefore(
        registry.registrationOf(playing.sessionId()), Instant.MAX);
    var released = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    assertThat(released.getLast().getHoldBack().getActionCase())
        .isEqualTo(HoldBackCommand.ActionCase.RELEASE);
    assertThat(released).anyMatch(response -> stops(response, playing));
  }

  // The server tells its listeners of a stored media segment only after the segment's job attempt
  // may stop, so a backward seek can start the next job attempt in between.
  @Test
  @DisplayName(
      "Should hold back no job attempt that reaches media stored before it started when the server"
          + " learns of that media only after the start")
  void shouldHoldBackNoJobAttemptThatReachesEarlierMediaWhenTheServerLearnsOfItAfterTheStart()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    delayedSegment = OptionalInt.of(31);
    var earlierRequest = request(playing.sessionId(), segmentName(31));
    var earlier = nextStart(playing);
    upload(earlier, 31, 31);
    var laterRequest = request(playing.sessionId(), segmentName(20));
    var later = nextStart(playing);
    deliverTheDelayedEvent();
    assertThat(earlierRequest.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);

    // Segments 21 to 31 hold 66 s, but the job attempt makes segment 31 a second time.
    upload(later, 20, 20);
    assertThat(laterRequest.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
    upload(later, 21, 31);
    lifecycle.suspendIfLastAccessedBefore(
        registry.registrationOf(playing.sessionId()), Instant.MAX);
    var sent = worker.responsesThrough(response -> stops(response, later));

    assertThat(sent).noneMatch(EstablishWorkerSessionResponse::hasHoldBack);
  }

  @Test
  @DisplayName(
      "Should hold back a job attempt that has passed the media stored right after its start when"
          + " the server learns of part of that media only after the start")
  void shouldHoldBackAJobAttemptThatHasPassedEarlierMediaWhenTheServerLearnsOfItAfterTheStart()
      throws Exception {
    var worker = registerWorker();
    var playing = startPlaying(worker);
    var farthestRequest = request(playing.sessionId(), segmentName(32));
    upload(nextStart(playing), 32, 32);
    assertThat(farthestRequest.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
    delayedSegment = OptionalInt.of(31);
    var earlierRequest = request(playing.sessionId(), segmentName(31));
    upload(nextStart(playing), 31, 31);
    var laterRequest = request(playing.sessionId(), segmentName(30));
    var later = nextStart(playing);
    deliverTheDelayedEvent();
    assertThat(earlierRequest.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);

    upload(later, 30, 30);
    assertThat(laterRequest.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
    upload(later, 31, 41);
    var held = worker.responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);

    assertThat(held.getLast().getHoldBack().getHold().getJobAttemptsList())
        .containsExactly(heldBack(later.job(), Duration.ofSeconds(36)));
  }

  // Pauses the upload of segment 12 inside its publication, holding its connection's monitor, and
  // parks a stop for that attempt holding the server's monitor. Segment 6 puts the viewer 30 s
  // behind, so its request releases the hold and must arrive before publication gives up at 5 s.
  private void assertSegmentSixArrivesAndReleasesTheHoldWhileAPublicationAndAStopWait(
      Playing playing) throws Exception {
    publications.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var publishing = playing.worker().uploadMediaSegment(playing.job(), 12);
    publications.awaitPausedPublication();
    var attemptId = ProtoUuid.fromProto(playing.job().getJobAttemptId());
    try (var waitingStop =
        BoundedTask.start(() ->
            sessions.stopVariant(
                registry.registrationOf(playing.sessionId()), "480p", attemptId))) {
      await().atMost(REQUEST_LIMIT).until(waitingStop::isBlockedOnAMonitor);

      var delivery = request(playing.sessionId(), segmentName(6)).await(Duration.ofSeconds(2));

      assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
      var released = playing.worker().responsesThrough(EstablishWorkerSessionResponse::hasHoldBack);
      assertThat(released.getLast().getHoldBack().getActionCase())
          .isEqualTo(HoldBackCommand.ActionCase.RELEASE);
      publications.releasePublication();
      publishing.get(REQUEST_LIMIT.toSeconds(), TimeUnit.SECONDS);
      assertThat(waitingStop.await(REQUEST_LIMIT)).isTrue();
      var stopped =
          playing.worker().responsesThrough(EstablishWorkerSessionResponse::hasStopVariant);
      assertThat(stopped.getLast().getStopVariant().getJobAttemptId())
          .isEqualTo(playing.job().getJobAttemptId());
    }
  }

  private LoopbackWorker registerWorker() throws InterruptedException {
    var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
    channels.add(channel);
    var worker = LoopbackWorker.registrar(sessions).register(channel, WORKER_ID, 8);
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

  // A stream session that starts at 480p, whose player has received its first media segment.
  private Playing startPlaying(LoopbackWorker worker) throws Exception {
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();
    var session =
        accepted(
            streamingService.createSession(
                createStreamSessionCommand(mediaFile.getId(), UUID.randomUUID(), options)));
    var job = worker.nextJobs(1).getFirst();
    worker.reportStarted(job);
    var playing = new Playing(session.getStreamSessionId(), job, worker);
    var first = request(playing.sessionId(), segmentName(0));
    upload(playing, 0, 0);
    assertThat(first.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
    return playing;
  }

  // A stream session whose first variant copies the video, and whose player has received that
  // variant's first media segment.
  private Playing startPlayingTheFirstVariant(LoopbackWorker worker) throws Exception {
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();
    var session =
        accepted(
            streamingService.createSession(
                createStreamSessionCommand(mediaFile.getId(), UUID.randomUUID(), options)));
    var job = worker.nextJobs(1).getFirst();
    worker.reportStarted(job);
    var playing = new Playing(session.getStreamSessionId(), job, worker);
    var label = job.getVariant().getVariantLabel();
    var first =
        BoundedTask.start(() ->
            coordinator.deliver(
                session.getRegistration(),
                label,
                SegmentNames.storedSegmentName(label, SegmentNames.mediaSegmentName(0))));
    requests.add(first);
    upload(playing, 0, 0);
    assertThat(first.await(REQUEST_LIMIT)).isInstanceOf(SegmentDelivery.Ready.class);
    return playing;
  }

  // Keyframes every 6 s up to 78 s, then none until 240 s and every 6 s after it, so that a stream
  // copy's segment from 78 s merges the slots up to 240 s.
  private static KeyframeKnowledge keyframesWithAMergedSegmentFrom78Seconds() {
    var seconds =
        LongStream.concat(
            LongStream.rangeClosed(0, 13).map(slot -> slot * 6),
            LongStream.iterate(240, second -> second <= 7200, second -> second + 6));
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(seconds.mapToObj(second -> new KeyframePosition(second, second)).toList())
            .build());
  }

  // The job attempt that the stream session's newest request relocated to its segment.
  private Playing nextStart(Playing playing) throws InterruptedException {
    var job =
        playing
            .worker()
            .responsesThrough(EstablishWorkerSessionResponse::hasStartVariant)
            .getLast()
            .getStartVariant()
            .getJob();
    playing.worker().reportStarted(job);
    return new Playing(playing.sessionId(), job, playing.worker());
  }

  private static boolean stops(EstablishWorkerSessionResponse response, Playing playing) {
    return response.hasStopVariant()
        && response.getStopVariant().getJobAttemptId().equals(playing.job().getJobAttemptId());
  }

  private Uuid attemptOf(Playing playing) {
    var session = registry.findById(playing.sessionId()).orElseThrow();
    return ProtoUuid.toProto(session.getVariantHandle("480p").orElseThrow().attemptId());
  }

  // java.time.Duration and the protobuf Duration share a simple name.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static HeldBackJobAttempt heldBack(VariantJob job, Duration releaseAfter) {
    return HeldBackJobAttempt.newBuilder()
        .setJobAttemptId(job.getJobAttemptId())
        .setReleaseAfter(
            com.google.protobuf.Duration.newBuilder().setSeconds(releaseAfter.toSeconds()))
        .build();
  }

  // The loopback worker uploads each media segment of its job attempt over the worker contract.
  private static void upload(Playing playing, int firstSegment, int lastSegment) throws Exception {
    for (var index = firstSegment; index <= lastSegment; index++) {
      playing
          .worker()
          .uploadMediaSegment(playing.job(), index)
          .get(REQUEST_LIMIT.toSeconds(), TimeUnit.SECONDS);
    }
  }

  private BoundedTask<SegmentDelivery> request(UUID sessionId, String segmentName) {
    var registration = registry.registrationOf(sessionId);
    var delivery = BoundedTask.start(() -> coordinator.deliver(registration, "480p", segmentName));
    requests.add(delivery);
    return delivery;
  }

  // A publication reaches the pauser as the application's event does, except the first one of a
  // segment that the test delays.
  private void forwardPublication(Object event) {
    if (!(event instanceof MediaSegmentPublishedEvent published)) {
      return;
    }

    var delayed = OptionalInt.of(published.segmentIndex()).equals(delayedSegment);
    if (delayed && delayedEvent.complete(published)) {
      return;
    }

    publicationListener.onMediaSegmentPublished(published);
  }

  private void deliverTheDelayedEvent() throws Exception {
    publicationListener.onMediaSegmentPublished(
        delayedEvent.get(REQUEST_LIMIT.toSeconds(), TimeUnit.SECONDS));
  }

  private static String segmentName(int index) {
    return SegmentNames.storedSegmentName("480p", SegmentNames.mediaSegmentName(index));
  }

  private record Playing(UUID sessionId, VariantJob job, LoopbackWorker worker) {}
}
