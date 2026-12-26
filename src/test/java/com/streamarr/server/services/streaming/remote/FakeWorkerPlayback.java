package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.v1.AudioFeature.AUDIO_FEATURE_RENDITIONS;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static com.streamarr.transcode.v1.VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamSessionServiceFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.VariantWakes;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptEndedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptStartConfirmedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.ServerUploadBudget;
import com.streamarr.server.services.streaming.streamsession.ShortCopyListener;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.streaming.streamsession.ViewerStatusListener;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.SegmentRequestWaits;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptProgress;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Status;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Playback on workers that a test drives without a socket. Segments last 6 s, and every stream
 * session has the default ladder, which lists 480p first.
 */
final class FakeWorkerPlayback {

  static final Duration BOUND = Duration.ofSeconds(5);
  private static final WorkerVerifiedVideoEncoder SOFTWARE_ENCODER =
      softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264");

  private static final WorkerVerifiedVideoEncoder HARDWARE_ENCODER =
      keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc");

  private final MutableClock clock = new MutableClock();
  private final SegmentRequestWaits requestWaits = new SegmentRequestWaits();
  private final PausingSegmentStore store =
      new PausingSegmentStore(new FakeSegmentStore(), requestWaits::looks);
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions()
              .segmentStore(store)
              .stillRegistered(streamSessions::isRegistered)
              .eventPublisher(this::publish));
  private final SteeredTranscodeExecutor transcodeExecutor =
      new SteeredTranscodeExecutor(
          new RemoteTranscodeExecutor(listener.sessions(), SOURCE_NAMESPACE_ID, Path.of("/media")));
  private final StreamingProperties properties;
  private final BegunWaits begunWaits = new BegunWaits();
  private final AtomicReference<ApplicationEventPublisher> playbackSessions =
      new AtomicReference<>(_ -> {});
  private final AtomicReference<Optional<BoundedTask.Action>> beforeAConfirmedStartIsHandled =
      new AtomicReference<>(Optional.empty());
  private final StreamingRigFixture.StreamingRig rig;
  private final ViewerStatusListener viewerStatusListener;
  private final ShortCopyListener shortCopies;

  FakeWorkerPlayback() {
    this(StreamingProperties.builder().build());
  }

  FakeWorkerPlayback(StreamingProperties properties) {
    this(properties, StreamingRigFixture.StreamingRig::viewerStatusListener);
  }

  /** Playback that sends the news of a worker's report on another thread, as the server does. */
  static FakeWorkerPlayback sendingViewerStatusOnOtherThreads() {
    return new FakeWorkerPlayback(
        StreamingProperties.builder().build(),
        streamingRig -> new ViewerStatusListener(streamingRig.lifecycle()));
  }

  private FakeWorkerPlayback(
      StreamingProperties properties,
      Function<StreamingRigFixture.StreamingRig, ViewerStatusListener> viewerStatus) {
    this.properties = properties;
    rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(streamSessions)
            .heldRequests(listener.sessions().heldSegmentRequests())
            .eventPublisher(event -> playbackSessions.get().publishEvent(event))
            .clock(clock)
            .nanoClock(this::readAsAWaitBegins)
            .build();
    viewerStatusListener = viewerStatus.apply(rig);
    shortCopies = new ShortCopyListener(rig.lifecycle(), this::publish);
  }

  // A segment request reads this clock once each time it begins to wait.
  private long readAsAWaitBegins() {
    begunWaits.add();
    return requestWaits.nanoTime();
  }

  // As the server's listeners do.
  private void publish(Object event) {
    switch (event) {
      case MediaSegmentPublishedEvent published ->
          rig.mediaSegmentPublications().onMediaSegmentPublished(published);
      case JobAttemptStartConfirmedEvent started -> {
        runBeforeAConfirmedStartIsHandled();
        rig.jobAttemptProgress().onJobAttemptStartConfirmed(started);
        viewerStatusListener.onJobAttemptStartConfirmed(started);
      }
      case JobAttemptProgressedEvent progressed -> {
        rig.jobAttemptProgress().onJobAttemptProgressed(progressed);
        viewerStatusListener.onJobAttemptProgressed(progressed);
      }
      case JobAttemptCompletedEvent completed -> shortCopies.onJobAttemptCompleted(completed);
      case JobAttemptEndedEvent ended -> viewerStatusListener.onJobAttemptEnded(ended);
      default -> {
        // No test of these workers needs the other events.
      }
    }
  }

  /** Hands what segment delivery finds to the playback sessions, on its own thread. */
  void announceTo(ApplicationEventPublisher playbackSessions) {
    this.playbackSessions.set(playbackSessions);
  }

  MutableClock clock() {
    return clock;
  }

  /** The disk with the media segments of every stream session. */
  PausingSegmentStore disk() {
    return store;
  }

  /**
   * Runs the callback once the server has recorded the next start that a worker confirms, and
   * before the variant's lifecycle learns of it.
   */
  void beforeTheNextConfirmedStartIsHandled(BoundedTask.Action callback) {
    beforeAConfirmedStartIsHandled.set(Optional.of(callback));
  }

  private void runBeforeAConfirmedStartIsHandled() {
    var callback = beforeAConfirmedStartIsHandled.getAndSet(Optional.empty());
    if (callback.isEmpty()) {
      return;
    }

    try {
      callback.get().run();
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  /** A worker that uses the viewer's status, chooses what it pauses, makes room and copies HDR. */
  ReportingWorker connectWorkerChoosingPauses(int slots) {
    return ReportingWorker.connect(listener, workerChoosingPauses(slots));
  }

  ReportingWorker connectWorkerChoosingPauses(int slots, PausingTransport connection) {
    return ReportingWorker.connect(listener, workerChoosingPauses(slots), connection);
  }

  /** As {@link #connectWorkerChoosingPauses(int)}, with an encoder that every start prefers. */
  ReportingWorker connectHardwareWorkerChoosingPauses(int slots) {
    var registration = workerChoosingPauses(slots).toBuilder();
    registration.getCapabilitiesBuilder().clearVideoEncoders().addVideoEncoders(HARDWARE_ENCODER);
    return ReportingWorker.connect(listener, registration.build());
  }

  /** A worker that knows none of that. */
  ReportingWorker connectWorkerWithoutSupport(int slots) {
    return ReportingWorker.connect(listener, workerWithoutSupport(slots));
  }

  private static WorkerRegistration workerChoosingPauses(int slots) {
    var registration = workerWithoutSupport(slots).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .setChoosesPausesAndMakesRoom(true)
        .addVideoCopyFeatures(VIDEO_COPY_FEATURE_PLANNED_OUTPUT);
    return registration.build();
  }

  private static WorkerRegistration workerWithoutSupport(int slots) {
    var registration =
        registration(UUID.randomUUID(), SOFTWARE_ENCODER).toBuilder().setAvailableSlots(slots);
    registration.getCapabilitiesBuilder().addAudioFeatures(AUDIO_FEATURE_RENDITIONS);
    return registration.build();
  }

  /** A streaming service on these workers. The caller adds its media files and their probes. */
  StreamSessionService.StreamSessionServiceBuilder streamSessionServiceBuilder(
      MeterRegistry meters) {
    return StreamSessionServiceFixture.streamSessionServiceBuilder()
        .connectedWorkers(transcodeExecutor)
        .segmentStore(store)
        .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(properties)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(streamSessions)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .variantWakes(wakes())
        .clock(clock);
  }

  /** The upload budget that these server settings hold, for the playlists on these workers. */
  ServerUploadBudget uploadBudget(ServerSettingsService serverSettings) {
    return ServerUploadBudget.builder()
        .serverSettings(serverSettings)
        .runtimeRegistry(streamSessions)
        .producerLifecycle(rig.lifecycle())
        .otherInstances(Map::of)
        .properties(properties)
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }

  StreamSession watching480p() {
    var session = defaultLadderSessionBuilder().build();
    streamSessions.register(session);
    return rig.lifecycle().startListedVariant(session, firstListedVariant(session));
  }

  /** A stream session that copies the source's video. */
  StreamSession watchingACopy() {
    var session = defaultSessionBuilder().build();
    streamSessions.register(session);
    return rig.lifecycle().startListedVariant(session, firstListedVariant(session));
  }

  /** A stream session that started again from its signed decisions, so it has no job attempt. */
  StreamSession startedAgain() {
    var session = defaultLadderSessionBuilder().build();
    streamSessions.register(session);
    return session;
  }

  /** The player has received the first media segment of 480p, which the worker runs. */
  StreamSession playing480p(ReportingWorker worker) throws Exception {
    var session = watching480p();
    try (var request = requesting(session, "480p/segment0.m4s")) {
      store(worker, startedJobs(worker).getLast(), "segment0.m4s");
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    return session;
  }

  /** A segment request that waits for its segment when this returns. */
  BoundedTask<SegmentDelivery> requesting(StreamSession session, String segmentName) {
    return awaitWaiting(startRequest(session, segmentName));
  }

  /** As {@link #requesting}, for the only variant of {@link #watchingACopy}. */
  BoundedTask<SegmentDelivery> requestingTheCopy(StreamSession session, String segmentName) {
    return awaitWaiting(
        requestWaits.start(() ->
            rig.coordinator()
                .deliver(session.getRegistration(), StreamSession.defaultVariant(), segmentName)));
  }

  BoundedTask<SegmentDelivery> requestingAudio(
      StreamSession session, int streamIndex, String segmentName) {
    return awaitWaiting(
        requestWaits.start(() ->
            rig.coordinator()
                .deliverAudioRendition(session.getRegistration(), streamIndex, segmentName)));
  }

  /** A request for an audio rendition of the stream, which its playlist lists. */
  BoundedTask<SegmentDelivery> startAudioRequest(
      StreamSession session, int streamIndex, String segmentName) {
    assertThat(session.getTranscodeDecision().deliversAudioRendition(streamIndex)).isTrue();
    return requestWaits.start(() ->
        rig.coordinator()
            .deliverAudioRendition(session.getRegistration(), streamIndex, segmentName));
  }

  /** Returns once the request has looked for its segment and waits for it. */
  BoundedTask<SegmentDelivery> awaitWaiting(BoundedTask<SegmentDelivery> request) {
    return requestWaits.awaitWaiting(request);
  }

  /** Lets {@link #awaitWaiting} return only once the request has looked and waits again. */
  void forgetWait(BoundedTask<SegmentDelivery> request) {
    requestWaits.forgetWait(request);
  }

  BoundedTask<SegmentDelivery> startRequest(StreamSession session, String segmentName) {
    var variantLabel = segmentName.substring(0, segmentName.indexOf('/'));
    return requestWaits.start(
        () -> rig.coordinator().deliver(session.getRegistration(), variantLabel, segmentName));
  }

  /** The player requests a segment of the variant that the worker was asked to run. */
  BoundedTask<SegmentDelivery> startRequest(Started started, String segmentName) {
    return requestWaits.start(() ->
        rig.coordinator().deliver(registrationOf(started), started.variantLabel(), segmentName));
  }

  /** Lets every waiting request look at its variant again, as one does when its time is up. */
  void wake(StreamSession session) {
    rig.coordinator().wakeHeldRequests(session.getRegistration());
  }

  /** Wakes the stream session's only request, and returns once it has looked and waits again. */
  void lookAgain(StreamSession session, BoundedTask<SegmentDelivery> request) {
    awaitWaiting(request);
    begunWaits.forgetEarlier();
    wake(session);
    begunWaits.awaitNext();
  }

  /** As {@link #wake(StreamSession)}, only for the requests that wait on this variant. */
  void wake(StreamSession session, String variantLabel) {
    listener.sessions().heldSegmentRequests().wakeVariant(session.getRegistration(), variantLabel);
  }

  /** As {@link #wake(StreamSession)}, for the stream session that the worker was asked to run. */
  void wake(Started started) {
    rig.coordinator().wakeHeldRequests(registrationOf(started));
  }

  /** A segment that no running job attempt stored, as the late upload of an ended one can. */
  void storeLate(StreamSession session, String segmentName) {
    store.storeSegment(session.getRegistration(), segmentName, new byte[] {1});
    wake(session);
  }

  /** The stream session that the worker was asked to run. */
  StreamSession sessionOf(Started started) {
    return streamSessions.findById(started.streamSessionId()).orElseThrow();
  }

  private StreamSessionRegistration registrationOf(Started started) {
    return streamSessions.registrationOf(started.streamSessionId());
  }

  VariantWakes wakes() {
    return listener.sessions().heldSegmentRequests();
  }

  /** Steers what happens between two questions that the server asks about its workers. */
  SteeredTranscodeExecutor transcodeExecutor() {
    return transcodeExecutor;
  }

  /** The worker that the server still knows to have stopped the job attempt to make room. */
  Optional<ExecutionTargetId> takeStopToMakeRoom(StreamSession session, Started stopped) {
    return transcodeExecutor.takeStopToMakeRoom(
        session.getRegistration(), fromProto(stopped.jobAttemptId()));
  }

  /** What the server does to every waiting call as soon as it shuts down. */
  void wakeEveryCallForShutdown() {
    listener.sessions().heldSegmentRequests().wakeEveryRequestForShutdown();
  }

  /** What the regular sweep does to a stream session; answers whether it was idle. */
  boolean suspendIfIdle(StreamSessionRegistration registration) {
    return rig.lifecycle()
        .suspendIfLastAccessedBefore(
            registration, clock.instant().minus(properties.sessionTimeout()));
  }

  /** Whether the server still holds the stream session that the worker was asked to run. */
  boolean knows(Started started) {
    return streamSessions.findById(started.streamSessionId()).isPresent();
  }

  /** Requests a segment that is already stored. */
  void fetch(StreamSession session, String segmentName) throws Exception {
    try (var request = startRequest(session, segmentName)) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  void report(StreamSession session, int positionSeconds, PlaybackState state) {
    streamSessions.updatePlaybackState(session.getRegistration(), positionSeconds, state);
    announceAReport(session);
  }

  /** What the server announces for each report, also when a newer one has already been handled. */
  void announceAReport(StreamSession session) {
    viewerStatusListener.onStreamSessionTimelineReported(
        new StreamSessionTimelineReportedEvent(session.getRegistration()));
  }

  static List<VariantJob> startedJobs(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(EstablishWorkerSessionResponse::hasStartVariant)
        .map(command -> command.getStartVariant().getJob())
        .toList();
  }

  static List<VariantJob> startedJobs(ReportingWorker worker, String variantLabel) {
    return startedJobs(worker).stream()
        .filter(job -> job.getVariant().getVariantLabel().equals(variantLabel))
        .toList();
  }

  static List<Uuid> stoppedJobAttempts(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(EstablishWorkerSessionResponse::hasStopVariant)
        .map(command -> command.getStopVariant().getJobAttemptId())
        .toList();
  }

  /** Stores the media segments that follow the first one, up to and with the last. */
  static void storeThrough(ReportingWorker worker, VariantJob job, int last) {
    IntStream.rangeClosed(1, last).forEach(index -> store(worker, job, "segment" + index + ".m4s"));
  }

  /** An upload whose segment the store holds back until {@link #finishStoring}. */
  BoundedTask<Status> startStoring(Started started, String segmentName)
      throws InterruptedException {
    started.reportStarted();
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var worker = started.worker();
    var segment = worker.segmentOf(started.command().getJob(), segmentName);
    var upload = BoundedTask.start(() -> worker.upload(segment));
    store.awaitPausedPublication();
    return upload;
  }

  void finishStoring() {
    store.releasePublication();
  }

  static void store(ReportingWorker worker, VariantJob job, String segmentName) {
    reportStarted(worker, job);
    assertThat(worker.upload(worker.segmentOf(job, segmentName)).isOk()).isTrue();
  }

  static void reportStarted(ReportingWorker worker, VariantJob job) {
    worker.reportStarted(
        JobAttemptStarted.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setEncoderBackend(SOFTWARE_ENCODER.getBackend())
            .build());
  }

  static void reportProgress(ReportingWorker worker, VariantJob job) {
    worker.reportProgress(
        JobAttemptProgress.newBuilder().setJobAttemptId(job.getJobAttemptId()).build());
  }

  static void reportCompleted(ReportingWorker worker, VariantJob job) {
    worker.reportCompleted(
        JobAttemptCompleted.newBuilder().setJobAttemptId(job.getJobAttemptId()).build());
  }

  static void reportFailed(ReportingWorker worker, VariantJob job, JobAttemptFailure failure) {
    worker.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(failure)
            .build());
  }
}
