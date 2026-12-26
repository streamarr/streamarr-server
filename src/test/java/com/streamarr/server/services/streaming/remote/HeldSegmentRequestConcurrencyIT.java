package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.awaitExposedWorker;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.google.protobuf.ByteString;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.JobAttemptDescriber;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.JobAttemptPauseCommands;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.SourceStreamWithoutSamples;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Holds segment requests against a real worker session server while a loopback worker uploads
 * segments and ends job attempts. The stall threshold lies far beyond every bound in these tests,
 * so a held request that misses its wake never ends its wait in time and fails the test.
 */
@Tag("IntegrationTest")
@DisplayName("Held Segment Request Concurrency Integration Tests")
class HeldSegmentRequestConcurrencyIT {

  private static final Path SOURCE_ROOT = Path.of("/media");
  private static final Duration UNREACHED_STALL_THRESHOLD = Duration.ofMinutes(10);
  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String SEGMENT_NAME = "segment0.m4s";
  private static final int HELD_REQUEST_COUNT = 16;

  @TempDir Path tempDir;

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final CapturingEventPublisher deliveryEvents = new CapturingEventPublisher();
  private PausingSegmentStore segmentStore;
  private WorkerSessionServer server;
  private WorkerSessions sessions;
  private LoopbackVariantWorker worker;
  private LookingTranscodeExecutor transcodeExecutor;
  private StreamingRig rig;
  private FakeRuntimeStreamSessionRegistry registry;
  private final List<UUID> startedSessionIds = new ArrayList<>();
  private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();

  @BeforeEach
  void setUp() throws Exception {
    segmentStore = new PausingSegmentStore(new LocalSegmentStore(tempDir.resolve("segments")));
    var configuration = serverConfigurationBuilder().build();
    server = new WorkerSessionServer(configuration);
    sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(segmentStore)
            .meterRegistry(meterRegistry)
            .build();
    sessions.start();
    worker = LoopbackVariantWorker.register(server.port(), sessions);
    registry = new FakeRuntimeStreamSessionRegistry();
    useSourceRoot(SOURCE_ROOT);
  }

  private void useSourceRoot(Path sourceRoot) {
    transcodeExecutor =
        new LookingTranscodeExecutor(
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, sourceRoot));
    rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(UNREACHED_STALL_THRESHOLD)
                    .build())
            .runtimeRegistry(registry)
            .heldRequests(sessions.heldSegmentRequests())
            .eventPublisher(deliveryEvents)
            .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (segmentStore != null) {
      segmentStore.releasePublication();
    }

    // Ending each session wakes any request still held, so no request thread outlives the test.
    startedSessionIds.forEach(this::end);
    requests.close();

    if (worker != null) {
      worker.close();
    }

    if (sessions != null) {
      sessions.close();
    }
  }

  @Test
  @DisplayName("Should answer every request held on one segment when the worker uploads it")
  void shouldAnswerEveryRequestHeldOnOneSegmentWhenTheWorkerUploadsIt() throws Exception {
    var session = startedSession();
    var job = worker.nextJob();
    var uploaded = segmentBytes("every held request");

    var deliveries = new ArrayList<Future<SegmentDelivery>>();
    for (var request = 0; request < HELD_REQUEST_COUNT; request++) {
      deliveries.add(deliverAsync(session));
    }

    // Every request has looked at its running producer and found no segment.
    transcodeExecutor.awaitLooks(HELD_REQUEST_COUNT);

    worker.upload(job, SEGMENT_NAME, uploaded).get(BOUND.toSeconds(), TimeUnit.SECONDS);

    for (var delivery : deliveries) {
      assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
          .extracting(StoredSegments::bytes)
          .isEqualTo(uploaded);
    }
  }

  @Test
  @DisplayName(
      "Should answer a held request unrecoverable when the replacement job attempt cannot be mapped")
  void shouldAnswerAHeldRequestUnrecoverableWhenTheReplacementJobAttemptCannotBeMapped()
      throws Exception {
    try (var caseIgnoring = Jimfs.newFileSystem(Configuration.osX())) {
      useSourceRoot(caseIgnoring.getPath("/media/movies"));
      var session = startedSession(caseIgnoring.getPath("/media/movies/movie.mkv"));
      var job = worker.nextJob();
      // The root mounts in other letter case, so the replacement's source no longer maps.
      Files.createDirectories(caseIgnoring.getPath("/media/Movies"));
      var delivery = deliverAsync(session);
      transcodeExecutor.awaitLooks(1);

      endJobAttempt(session, job);

      assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }
  }

  @Test
  @DisplayName("Should hold no request when ending the stream session ends every held request")
  void shouldHoldNoRequestWhenEndingTheStreamSessionEndsEveryHeldRequest() throws Exception {
    var session = startedSession();
    worker.nextJob();

    var deliveries = new ArrayList<Future<SegmentDelivery>>();
    for (var request = 0; request < HELD_REQUEST_COUNT; request++) {
      deliveries.add(deliverAsync(session));
    }

    transcodeExecutor.awaitLooks(HELD_REQUEST_COUNT);

    end(session.getStreamSessionId());

    for (var delivery : deliveries) {
      assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
          .isEqualTo(new SegmentDelivery.SessionEnded());
    }

    assertThat(meterRegistry.get("streamarr.streaming.held_segment_requests").gauge().value())
        .isZero();
  }

  @Test
  @DisplayName(
      "Should answer every held request as cancelled at once when the server begins to shut down")
  void shouldAnswerEveryHeldRequestAsCancelledAtOnceWhenTheServerBeginsToShutDown()
      throws Exception {
    var session = startedSession();
    worker.nextJob();

    var deliveries = new ArrayList<Future<SegmentDelivery>>();
    for (var request = 0; request < HELD_REQUEST_COUNT; request++) {
      deliveries.add(deliverAsync(session));
    }

    transcodeExecutor.awaitLooks(HELD_REQUEST_COUNT);

    sessions.onApplicationEvent(new ContextClosedEvent(new GenericApplicationContext()));

    for (var delivery : deliveries) {
      assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
          .isEqualTo(new SegmentDelivery.Cancelled());
    }

    assertThat(meterRegistry.get("streamarr.streaming.held_segment_requests").gauge().value())
        .isZero();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RaceOrder.class)
  @DisplayName(
      "Should answer a held request when its segment's upload races the death of its producer")
  void shouldAnswerHeldRequestWhenItsSegmentsUploadRacesTheDeathOfItsProducer(RaceOrder order)
      throws Exception {
    var session = startedSession();
    var job = worker.nextJob();
    var dyingAttempt = segmentBytes("the dying attempt");
    var dyingUpload = new AtomicReference<CompletableFuture<UploadSegmentResponse>>();
    // Both events land after the request found its producer running and its segment missing, and
    // before it waits: the request must still wake, then see the segment or the death.
    transcodeExecutor.afterNextLook(() -> {
      if (order == RaceOrder.UPLOAD_BEFORE_DEATH) {
        dyingUpload.set(worker.uploadAndAwait(job, SEGMENT_NAME, dyingAttempt));
      }

      endJobAttempt(session, job);
      if (order == RaceOrder.DEATH_BEFORE_UPLOAD) {
        dyingUpload.set(worker.uploadAndAwait(job, SEGMENT_NAME, dyingAttempt));
      }
    });

    var delivery = deliverAsync(session);

    switch (order) {
      case UPLOAD_BEFORE_DEATH -> {
        assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
            .extracting(StoredSegments::bytes)
            .isEqualTo(dyingAttempt);
        assertThat(dyingUpload.get()).isCompleted();
      }
      case DEATH_BEFORE_UPLOAD -> {
        var replacementAttempt = segmentBytes("the replacement attempt");
        var replacement = worker.nextJob();
        worker
            .upload(replacement, SEGMENT_NAME, replacementAttempt)
            .get(BOUND.toSeconds(), TimeUnit.SECONDS);

        assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
            .extracting(StoredSegments::bytes)
            .isEqualTo(replacementAttempt);
        assertThat(replacement.getJobAttemptId()).isNotEqualTo(job.getJobAttemptId());
        assertUploadRefused(dyingUpload.get());
      }
    }
  }

  static Stream<Arguments> failuresWithoutSamplesThatAReplacementAttemptRecovers() {
    var copy = remuxDecisionBuilder().build();
    var audioEncode =
        remuxDecisionBuilder()
            .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
            .audioDecision(AudioDecision.stereoAac())
            .audioStreamIndex(OptionalInt.of(1))
            .build();
    var withoutIndex = SourceStreamWithoutSamples.getDefaultInstance();
    return Stream.of(
        Arguments.of(Named.of("no stream", copy), List.of()),
        Arguments.of(
            Named.of("only entries without a stream index", copy),
            List.of(withoutIndex, withoutIndex)),
        Arguments.of(
            Named.of("only the encoded audio", audioEncode),
            List.of(SourceStreamWithoutSamples.newBuilder().setStreamIndex(1).build())));
  }

  // ADR 0094: a replacement attempt can pad a stream that it encodes, so only a copied stream
  // without samples ends the stream session's recovery.
  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresWithoutSamplesThatAReplacementAttemptRecovers")
  @DisplayName(
      "Should answer a held request from the replacement attempt when a job attempt without samples"
          + " names no copied stream")
  void
      shouldAnswerAHeldRequestFromTheReplacementAttemptWhenAJobAttemptWithoutSamplesNamesNoCopiedStream(
          TranscodeDecision decision, List<SourceStreamWithoutSamples> named) throws Exception {
    var session =
        defaultSessionBuilder()
            .sourcePath(SOURCE_ROOT.resolve("movie.mkv"))
            .transcodeDecision(decision)
            .build();
    registry.register(session);
    segmentStore.acceptSegmentsOf(session.getRegistration());
    startedSessionIds.add(session.getStreamSessionId());
    rig.lifecycle().startFirstListedVariant(session);
    var job = worker.nextJob();
    var delivery = deliverAsync(session);
    transcodeExecutor.awaitLooks(1);

    var released =
        sessions
            .heldSegmentRequests()
            .nextWake(session.getRegistration(), StreamSession.defaultVariant());
    worker.reportFailedWithoutSamples(job, named);
    assertThat(released.await(BOUND)).as("the server released the job attempt").isTrue();

    var replacement = worker.nextJob();
    var replacementAttempt = segmentBytes("the replacement attempt");
    worker
        .upload(replacement, SEGMENT_NAME, replacementAttempt)
        .get(BOUND.toSeconds(), TimeUnit.SECONDS);
    assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
        .extracting(StoredSegments::bytes)
        .isEqualTo(replacementAttempt);
    assertThat(replacement.getJobAttemptId()).isNotEqualTo(job.getJobAttemptId());
  }

  @Test
  @DisplayName(
      "Should answer a request that arrives while its segment is stored but not yet readable")
  void shouldAnswerRequestThatArrivesWhileItsSegmentIsStoredButNotYetReadable() throws Exception {
    var session = startedSession();
    var job = worker.nextJob();
    var uploaded = segmentBytes("a paused publication");
    segmentStore.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var upload = worker.upload(job, SEGMENT_NAME, uploaded);
    segmentStore.awaitPausedPublication();

    var delivery = deliverAsync(session);
    // The request found no segment and has begun to look at its producer.
    transcodeExecutor.awaitLooks(1);
    segmentStore.releasePublication();

    upload.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
        .extracting(StoredSegments::bytes)
        .isEqualTo(uploaded);
  }

  @Test
  @DisplayName(
      "Should answer a request that arrives after its segment is readable but before the upload wakes held requests")
  void shouldAnswerRequestThatArrivesAfterItsSegmentIsReadableButBeforeTheUploadWakesHeldRequests()
      throws Exception {
    var session = startedSession();
    var job = worker.nextJob();
    var uploaded = segmentBytes("a readable segment");
    segmentStore.pauseNextPublication(PublicationPause.AFTER_THE_SEGMENT_IS_READABLE);
    var upload = worker.upload(job, SEGMENT_NAME, uploaded);
    segmentStore.awaitPausedPublication();

    var delivery = deliverAsync(session);

    assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
        .extracting(StoredSegments::bytes)
        .isEqualTo(uploaded);
    assertThat(transcodeExecutor.looks()).isZero();
    segmentStore.releasePublication();
    upload.get(BOUND.toSeconds(), TimeUnit.SECONDS);
  }

  // The worker withdrew NVENC before it read a job sent for NVENC without the software flag, so it
  // ran the job on its software encoder, as the contract lets it (ADR 0044).
  @Test
  @DisplayName(
      "Should continue the held request's variant in software when its worker starts a job sent"
          + " for a hardware encoder that the worker withdrew")
  void shouldContinueTheHeldVariantInSoftwareWhenItsWorkerStartsAWithdrawnHardwareJobInSoftware()
      throws Exception {
    var libx264 =
        softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264").toBuilder()
            .setKeyframeVerified(true)
            .build();
    try (var encodingWorker =
        LoopbackVariantWorker.register(
            server.port(),
            sessions,
            WorkerCapabilities.newBuilder()
                .addVideoEncoders(
                    keyframeVerifiedHardwareEncoder(
                        VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"))
                .addSoftwareVideoEncoders(libx264))) {
      var session =
          defaultLadderSessionBuilder().sourcePath(SOURCE_ROOT.resolve("movie.mkv")).build();
      registry.register(session);
      segmentStore.acceptSegmentsOf(session.getRegistration());
      startedSessionIds.add(session.getStreamSessionId());
      rig.lifecycle().startFirstListedVariant(session);
      var job = encodingWorker.nextJob();
      var delivery =
          requests.submit(() ->
              rig.coordinator().deliver(session.getRegistration(), "480p", "480p/segment0.m4s"));
      transcodeExecutor.awaitLooks(1);

      encodingWorker.offerEncoders(libx264);
      encodingWorker.reportStarted(job, libx264);

      assertThat(delivery.get(BOUND.toSeconds(), TimeUnit.SECONDS))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(deliveryEvents.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
          .containsExactly(
              RequestedVariantHardwareEncoderFailedEvent.builder()
                  .registration(session.getRegistration())
                  .variantLabel("480p")
                  .build());
    }
  }

  private enum RaceOrder {
    UPLOAD_BEFORE_DEATH,
    DEATH_BEFORE_UPLOAD
  }

  private StreamSession startedSession() {
    return startedSession(SOURCE_ROOT.resolve("movie.mkv"));
  }

  private StreamSession startedSession(Path source) {
    var session = defaultSessionBuilder().sourcePath(source).build();
    registry.register(session);
    segmentStore.acceptSegmentsOf(session.getRegistration());
    startedSessionIds.add(session.getStreamSessionId());
    rig.lifecycle().startFirstListedVariant(session);
    return session;
  }

  private Future<SegmentDelivery> deliverAsync(StreamSession session) {
    return requests.submit(() ->
        rig.coordinator()
            .deliver(session.getRegistration(), StreamSession.defaultVariant(), SEGMENT_NAME));
  }

  // Removes the session and forgets it, as ending the session does.
  private void end(UUID sessionId) {
    registry.remove(reg(sessionId));
    rig.coordinator().wakeHeldRequests(reg(sessionId));
    rig.coordinator().forgetSession(reg(sessionId));
  }

  // Reports the job attempt failed, then waits until the server has released it: the release
  // fires the wake that the variant's held requests share.
  private void endJobAttempt(StreamSession session, VariantJob job) {
    var released =
        sessions
            .heldSegmentRequests()
            .nextWake(session.getRegistration(), StreamSession.defaultVariant());
    worker.reportFailed(job);
    try {
      assertThat(released.await(BOUND)).as("the server released the job attempt").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while the server released the job attempt", e);
    }
  }

  private static byte[] segmentBytes(String content) {
    return content.getBytes(StandardCharsets.UTF_8);
  }

  private static void assertUploadRefused(CompletableFuture<UploadSegmentResponse> upload) {
    assertThatThrownBy(() -> upload.get(BOUND.toSeconds(), TimeUnit.SECONDS))
        .rootCause()
        .matches(
            failure -> Status.fromThrowable(failure).getCode() == Status.Code.PERMISSION_DENIED);
  }

  /**
   * The remote executor, counting each look that recovery takes at a producer's liveness. A look
   * counts before the executor answers, and an armed action runs after it answers.
   */
  private static final class LookingTranscodeExecutor
      implements ConnectedWorkers, JobAttemptControl, JobAttemptPauseCommands {

    private final RemoteTranscodeExecutor delegate;
    private final Semaphore looks = new Semaphore(0);
    private final AtomicReference<Runnable> afterNextLook = new AtomicReference<>();

    private LookingTranscodeExecutor(RemoteTranscodeExecutor delegate) {
      this.delegate = delegate;
    }

    private void afterNextLook(Runnable action) {
      afterNextLook.set(action);
    }

    private void awaitLooks(int count) throws InterruptedException {
      assertThat(looks.tryAcquire(count, BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("%d held requests looked at the producer", count)
          .isTrue();
    }

    private int looks() {
      return looks.availablePermits();
    }

    @Override
    public boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
      return look(() -> delegate.isRunning(registration, variantLabel));
    }

    @Override
    public boolean isRunningWithoutKnownFailure(
        StreamSessionRegistration registration, String variantLabel) {
      return look(() -> delegate.isRunningWithoutKnownFailure(registration, variantLabel));
    }

    private boolean look(BooleanSupplier question) {
      looks.release();
      var running = question.getAsBoolean();
      var action = afterNextLook.getAndSet(null);
      if (action != null) {
        action.run();
      }

      return running;
    }

    @Override
    public Optional<ExecutionTargetId> runningExecutionTarget(
        StreamSessionRegistration registration, String variantLabel) {
      return delegate.runningExecutionTarget(registration, variantLabel);
    }

    @Override
    public boolean hasStarted(UUID jobAttemptId) {
      return delegate.hasStarted(jobAttemptId);
    }

    @Override
    public boolean choosesPausesAndMakesRoom(ExecutionTargetId target) {
      return delegate.choosesPausesAndMakesRoom(target);
    }

    @Override
    public TranscodeHandle start(TranscodeRequest request) {
      return delegate.start(request);
    }

    @Override
    public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
      return delegate.start(request, target);
    }

    @Override
    public void describe(UUID jobAttemptId, JobAttemptDescriber describer) {
      delegate.describe(jobAttemptId, describer);
    }

    @Override
    public void stop(StreamSessionRegistration registration) {
      delegate.stop(registration);
    }

    @Override
    public void stopAndForgetFailures(StreamSessionRegistration registration) {
      delegate.stopAndForgetFailures(registration);
    }

    @Override
    public void stopVariant(
        StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
      delegate.stopVariant(registration, variantLabel, attemptId);
    }

    @Override
    public boolean stopLeftVariant(LeftVariantStop stop) {
      return delegate.stopLeftVariant(stop);
    }

    @Override
    public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
      delegate.yieldToSeek(target, jobAttemptIds, holdLimit);
    }

    @Override
    public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
      delegate.holdBack(target, releaseAfterByJobAttempt);
    }

    @Override
    public Optional<TranscodeFailure> terminalFailure(StreamSessionRegistration registration) {
      return delegate.terminalFailure(registration);
    }

    @Override
    public boolean hasHardwareEncoderFailed(
        StreamSessionRegistration registration, String variantLabel) {
      return delegate.hasHardwareEncoderFailed(registration, variantLabel);
    }

    @Override
    public Optional<ExecutionTargetId> refusedCopyStart(
        StreamSessionRegistration registration, UUID jobAttemptId) {
      return delegate.refusedCopyStart(registration, jobAttemptId);
    }

    @Override
    public Optional<ExecutionTargetId> takeRefusedEncodeStart(
        StreamSessionRegistration registration, UUID jobAttemptId) {
      return delegate.takeRefusedEncodeStart(registration, jobAttemptId);
    }

    @Override
    public Optional<ExecutionTargetId> takeStopToMakeRoom(
        StreamSessionRegistration registration, UUID jobAttemptId) {
      return delegate.takeStopToMakeRoom(registration, jobAttemptId);
    }

    @Override
    public boolean isHealthy() {
      return delegate.isHealthy();
    }

    @Override
    public int availableSlots() {
      return delegate.availableSlots();
    }

    @Override
    public int availableSlots(VariantRequirements requirements) {
      return delegate.availableSlots(requirements);
    }

    @Override
    public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
      return delegate.executionTargets(requirements);
    }

    @Override
    public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
      return delegate.verifiedVideoCodecFamiliesByWorker();
    }

    @Override
    public EncoderInventory encoders(EncoderInventory.Scope scope) {
      return delegate.encoders(scope);
    }

    @Override
    public EncoderInventory encoders(EncoderInventory.Scope scope, TranscodeDecision decision) {
      return delegate.encoders(scope, decision);
    }

    @Override
    public List<WorkerVideoCopySupport> videoCopySupportByWorker() {
      return delegate.videoCopySupportByWorker();
    }

    @Override
    public boolean deliversAudioRenditions() {
      return delegate.deliversAudioRenditions();
    }
  }

  /** A worker session that the test drives: it receives variant jobs and uploads segments. */
  private static final class LoopbackVariantWorker implements AutoCloseable {

    private final ManagedChannel channel;
    private final WorkerIdentity identity;
    private final StreamObserver<EstablishWorkerSessionRequest> requests;
    private final BlockingQueue<EstablishWorkerSessionResponse> responses =
        new LinkedBlockingQueue<>();
    private WorkerSessionAccepted session;

    private LoopbackVariantWorker(int port, UUID workerId) {
      channel = plaintextChannelBuilder(port, workerId).build();
      identity =
          WorkerIdentity.newBuilder()
              .setWorkerId(toProto(workerId))
              .setBootId(toProto(UUID.randomUUID()))
              .build();
      requests =
          TranscodeWorkerServiceGrpc.newStub(channel)
              .establishWorkerSession(
                  new StreamObserver<>() {
                    @Override
                    public void onNext(EstablishWorkerSessionResponse value) {
                      responses.add(value);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                      // The test observes the session only through the commands it receives.
                    }

                    @Override
                    public void onCompleted() {
                      // The server ends the session when the test closes the channel.
                    }
                  });
    }

    private static LoopbackVariantWorker register(int port, WorkerSessions sessions)
        throws InterruptedException {
      return new LoopbackVariantWorker(port, WORKER_ID)
          .registerWith(sessions, WorkerCapabilities.newBuilder());
    }

    /** Another worker, with an id of its own and the capabilities. */
    private static LoopbackVariantWorker register(
        int port, WorkerSessions sessions, WorkerCapabilities.Builder capabilities)
        throws InterruptedException {
      return new LoopbackVariantWorker(port, UUID.randomUUID())
          .registerWith(sessions, capabilities);
    }

    // Returns once the sessions expose the worker.
    private LoopbackVariantWorker registerWith(
        WorkerSessions sessions, WorkerCapabilities.Builder capabilities)
        throws InterruptedException {
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setRegistration(
                  WorkerRegistration.newBuilder()
                      .setWorker(identity)
                      .setCapabilities(
                          capabilities.addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID)))
                      .setAvailableSlots(4))
              .build());
      session = nextResponse().getSessionAccepted();
      awaitExposedWorker(sessions, SOURCE_NAMESPACE_ID, fromProto(identity.getWorkerId()));
      return this;
    }

    private EstablishWorkerSessionResponse nextResponse() throws InterruptedException {
      var response = responses.poll(BOUND.toSeconds(), TimeUnit.SECONDS);
      assertThat(response).as("worker session response must arrive").isNotNull();
      return response;
    }

    /** The next job the server starts on this worker, skipping stop commands. */
    private VariantJob nextJob() throws InterruptedException {
      while (true) {
        var response = nextResponse();
        if (response.hasStartVariant()) {
          return response.getStartVariant().getJob();
        }
      }
    }

    private CompletableFuture<UploadSegmentResponse> upload(
        VariantJob job, String segmentName, byte[] data) {
      var response = new CompletableFuture<UploadSegmentResponse>();
      var upload =
          TranscodeWorkerServiceGrpc.newStub(channel)
              .uploadSegment(
                  new StreamObserver<>() {
                    @Override
                    public void onNext(UploadSegmentResponse value) {
                      response.complete(value);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                      response.completeExceptionally(throwable);
                    }

                    @Override
                    public void onCompleted() {
                      response.completeExceptionally(
                          new IllegalStateException("Segment upload closed without a response"));
                    }
                  });
      upload.onNext(
          UploadSegmentRequest.newBuilder().setMetadata(metadata(job, segmentName, data)).build());
      upload.onNext(UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(data)).build());
      upload.onCompleted();
      return response;
    }

    // Uploads and waits for the server's answer, accepted or refused.
    private CompletableFuture<UploadSegmentResponse> uploadAndAwait(
        VariantJob job, String segmentName, byte[] data) {
      var response = upload(job, segmentName, data);
      try {
        response.handle((_, _) -> null).get(BOUND.toSeconds(), TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new AssertionError("The server did not answer the segment upload", e);
      }

      return response;
    }

    private SegmentUploadMetadata metadata(VariantJob job, String segmentName, byte[] data) {
      return SegmentUploadMetadata.newBuilder()
          .setWorkerSessionId(session.getWorkerSessionId())
          .setWorker(identity)
          .setStreamSessionId(job.getStreamSessionId())
          .setJobId(job.getJobId())
          .setJobAttemptId(job.getJobAttemptId())
          .setVariantLabel(job.getVariant().getVariantLabel())
          .setSegmentName(segmentName)
          .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4)
          .setContentLengthBytes(data.length)
          .build();
    }

    // The server reads the session's events in order, so the change applies before a later start.
    private void offerEncoders(WorkerVerifiedVideoEncoder... encoders) {
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setVideoEncodersChanged(
                  VideoEncodersChanged.newBuilder().addAllVideoEncoders(List.of(encoders)))
              .build());
    }

    private void reportStarted(VariantJob job, WorkerVerifiedVideoEncoder encoder) {
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setJobAttemptStarted(
                  JobAttemptStarted.newBuilder()
                      .setJobAttemptId(job.getJobAttemptId())
                      .setEncoderBackend(encoder.getBackend()))
              .build());
    }

    private void reportFailed(VariantJob job) {
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setJobAttemptFailed(
                  JobAttemptFailed.newBuilder()
                      .setJobAttemptId(job.getJobAttemptId())
                      .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED))
              .build());
    }

    private void reportFailedWithoutSamples(
        VariantJob job, List<SourceStreamWithoutSamples> streams) {
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setJobAttemptFailed(
                  JobAttemptFailed.newBuilder()
                      .setJobAttemptId(job.getJobAttemptId())
                      .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES)
                      .addAllStreamsWithoutSamples(streams))
              .build());
    }

    @Override
    public void close() throws InterruptedException {
      requests.onCompleted();
      channel.shutdownNow().awaitTermination(BOUND.toSeconds(), TimeUnit.SECONDS);
    }
  }
}
