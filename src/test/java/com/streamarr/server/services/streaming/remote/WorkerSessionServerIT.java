package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.FREE_NOW;
import static com.streamarr.server.domain.streaming.EncoderInventory.Scope.VERIFIED;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.awaitExposedWorker;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.attemptFailure;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.SegmentUploadRefusals.statusDetails;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.SubtitleDecision;
import com.streamarr.server.domain.streaming.SubtitleMode;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.BlockingSegmentStore;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.ForwardingPreparedSegment;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.fixtures.WorkerProbeReporter;
import com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.DolbyVisionSampleEntry;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptStopped;
import com.streamarr.transcode.v1.KeyframePositionSource;
import com.streamarr.transcode.v1.KeyframePositions;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeKeyframes;
import com.streamarr.transcode.v1.ProbeMediaInfo;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadLimitReached;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionFailure;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoCopyFeature;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("IntegrationTest")
@DisplayName("Worker Session Server Integration Tests")
class WorkerSessionServerIT {

  private static final UUID AUTHENTICATED_WORKER_ID =
      UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID SOURCE_NAMESPACE_ID =
      UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  // Ten hours of keyframes at one keyframe per second.
  private static final int LONG_SOURCE_KEYFRAME_COUNT = 36_000;
  // Every entry takes the widest sint64 encoding, 10 bytes, so the test covers the largest
  // keyframe positions a worker can report for this many keyframes.
  private static final long WIDEST_KEYFRAME_TIME_DELTA = Long.MIN_VALUE;
  // ADR 0062 states the largest message that the server accepts on every call.
  private static final int SESSION_MESSAGE_LIMIT_BYTES = 131_072;

  private static final WorkerSessionServerConfiguration CONFIGURATION =
      serverConfigurationBuilder().build();

  private final WorkerSessionServer server = new WorkerSessionServer(CONFIGURATION);

  @ParameterizedTest
  @EnumSource(SessionEnd.class)
  @DisplayName("Should fail a pending probe when its session ends during segment publication")
  void shouldFailPendingProbeWhenItsSessionEndsDuringSegmentPublication(SessionEnd ending)
      throws Exception {
    var segmentStore = new PausedPublicationStore();
    var configuration =
        serverConfigurationBuilder()
            .probeTimeout(
                ending == SessionEnd.TIMED_OUT ? Duration.ofMillis(500) : Duration.ofMinutes(1))
            .probeCancellationTimeout(Duration.ofMillis(100))
            .build();
    var listener = new WorkerSessionServer(configuration);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(listener)
            .segmentStore(segmentStore)
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      var channel = workerChannel(listener.port());
      var identity = workerIdentity(UUID.randomUUID());
      try {
        var worker = connectProbeWorker(sessions, channel, identity);
        var session = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().hasStartVariant()).isTrue();
        var request =
            ProbeRequest.newBuilder()
                .setProbeAttemptId(toProto(UUID.randomUUID()))
                .setProbeVersion(1)
                .setSource(job.getSource())
                .build();
        var pending = dispatched(sessions.dispatchProbe(request));
        assertThat(worker.nextResponse().getStartProbe().getRequest()).isEqualTo(request);
        var bytes = ByteString.copyFromUtf8("segment").toByteArray();
        var metadata =
            segmentMetadata(session, identity, job).setContentLengthBytes(bytes.length).build();
        var upload = upload(channel, metadata, bytes);
        try {
          assertThat(segmentStore.entered.await(5, TimeUnit.SECONDS)).isTrue();
          assertThat(pending)
              .as("the probe must still be pending when segment publication holds the connection")
              .isNotDone();
          switch (ending) {
            case DISCONNECTED -> worker.close();
            case REPLACED -> {
              var replacement = connect(sessions, channel, workerIdentity(UUID.randomUUID()));
              assertThat(replacement.nextResponse().hasSessionAccepted()).isTrue();
            }
            case TIMED_OUT ->
                await()
                    .atMost(5, TimeUnit.SECONDS)
                    .untilAsserted(() ->
                        assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse());
          }

          assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
              .as("ended-session probe must fail while segment publication remains blocked")
              .isInstanceOf(ExecutionException.class)
              .hasCauseInstanceOf(
                  ending == SessionEnd.TIMED_OUT
                      ? TimeoutException.class
                      : ProbeExecutionException.class);
        } finally {
          segmentStore.release.countDown();
        }

        upload.get(5, TimeUnit.SECONDS);
      } finally {
        segmentStore.release.countDown();
        shutdown(channel);
      }
    }
  }

  @Nested
  @DisplayName("Named dispatch during segment publication")
  class NamedDispatch {

    private static final String PUBLISHED = "720p/segment0.m4s";
    private final PausedPublicationStore store = new PausedPublicationStore();
    private final WorkerSessions sessions = sessions(store);
    private final VariantJob publishing = variantJob();
    private ManagedChannel firstChannel;
    private ManagedChannel secondChannel;
    private LoopbackWorker first;
    private LoopbackWorker second;
    private ExecutionTargetId busy;
    private ExecutionTargetId free;
    private CompletableFuture<UploadSegmentResponse> upload;

    @BeforeEach
    void pauseFirstWorker() throws Exception {
      sessions.start();
      var otherId = UUID.randomUUID();
      firstChannel = workerChannel(server.port());
      secondChannel = plaintextChannelBuilder(server.port(), otherId).build();
      first = LoopbackWorker.registrar(sessions).register(firstChannel, 2);
      second = LoopbackWorker.registrar(sessions).register(secondChannel, otherId, 2);
      busy = first.target();
      free = second.target();
      assertThat(sessions.dispatchTo(busy, registered(publishing), Optional.empty()))
          .isInstanceOf(JobDispatch.Dispatched.class);
      assertThat(first.nextResponse().getStartVariant().getJob()).isEqualTo(publishing);
      upload = first.uploadMediaSegment(publishing, 0);
      assertThat(store.entered.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @AfterEach
    void releaseWorkers() throws InterruptedException {
      store.release.countDown();
      first.close();
      second.close();
      sessions.close();
      shutdown(firstChannel);
      shutdown(secondChannel);
    }

    @Test
    @DisplayName(
        "Should dispatch to the publishing worker and another worker when its publication is paused")
    void shouldDispatchToThePublishingWorkerAndAnotherWorkerWhenItsPublicationIsPaused()
        throws Exception {
      var duringPublication = variantJob();
      assertThat(started(dispatch(busy, duringPublication)).get(5, TimeUnit.SECONDS)).isTrue();
      assertThat(first.nextResponse().getStartVariant().getJob()).isEqualTo(duringPublication);
      assertDeliveredToSecondWorker(variantJob());
      assertThat(upload).isNotDone();

      store.release.countDown();
      upload.get(5, TimeUnit.SECONDS);
      assertThat(store.segmentExists(reg(fromProto(publishing.getStreamSessionId())), PUBLISHED))
          .isTrue();
    }

    @Test
    @DisplayName(
        "Should stop the publishing job attempt and send seek and hold commands to another worker"
            + " when its publication is paused")
    void shouldStopTheJobAttemptAndSendSeekAndHoldCommandsWhenItsPublicationIsPaused()
        throws Exception {
      var other = variantJob();
      assertDeliveredToSecondWorker(other);
      var attempt = fromProto(other.getJobAttemptId());
      var stop =
          new FutureTask<>(() ->
              sessions.stopVariant(
                  reg(fromProto(publishing.getStreamSessionId())),
                  publishing.getVariant().getVariantLabel(),
                  fromProto(publishing.getJobAttemptId())));
      var commands =
          new FutureTask<>(
              () -> {
                sessions.yieldToSeek(free, Set.of(attempt), Duration.ofSeconds(3));
                sessions.holdBack(free, Map.of(attempt, Duration.ofSeconds(3)));
              },
              null);

      assertThat(started(stop).get(5, TimeUnit.SECONDS)).isTrue();
      started(commands).get(5, TimeUnit.SECONDS);

      assertThat(first.nextResponse().getStopVariant().getJobAttemptId())
          .isEqualTo(publishing.getJobAttemptId());
      assertThat(List.of(second.nextResponse(), second.nextResponse()))
          .extracting(EstablishWorkerSessionResponse::getCommandCase)
          .containsExactly(
              EstablishWorkerSessionResponse.CommandCase.YIELD_TO_SEEK,
              EstablishWorkerSessionResponse.CommandCase.HOLD_BACK);
      assertThat(upload).isNotDone();
      store.release.countDown();
      upload.get(5, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName(
        "Should drain the winner of the last slot when closing while a publication is paused")
    void shouldDrainTheWinnerOfTheLastSlotWhenClosingWhileAPublicationIsPaused() throws Exception {
      var one = variantJob();
      var two = variantJob();
      var held = sessions.heldSegmentRequests();
      try (var firstWake = held.nextWake(reg(fromProto(one.getStreamSessionId())), "720p");
          var secondWake = held.nextWake(reg(fromProto(two.getStreamSessionId())), "720p")) {
        var firstDispatch = started(dispatch(busy, one));
        var secondDispatch = started(dispatch(busy, two));
        var firstWon = firstDispatch.get(5, TimeUnit.SECONDS);
        assertThat(secondDispatch.get(5, TimeUnit.SECONDS)).isNotEqualTo(firstWon);
        assertThat(upload).isNotDone();

        started(new FutureTask<>(sessions::close, null)).get(5, TimeUnit.SECONDS);
        assertThat(firstWake.await(Duration.ZERO)).isEqualTo(firstWon);
        assertThat(secondWake.await(Duration.ZERO)).isEqualTo(!firstWon);
      }

      var afterClose = registered(variantJob());
      assertThatThrownBy(() -> sessions.dispatchTo(free, afterClose, Optional.empty()))
          .isInstanceOf(IllegalStateException.class);
      sessions.start();
      assertThat(sessions.dispatchTo(busy, registered(variantJob()), Optional.empty()))
          .isInstanceOf(JobDispatch.Refused.class);
    }

    @Test
    @DisplayName(
        "Should stop only the selected stream when another stream starts on a second worker")
    void shouldStopOnlyTheSelectedStreamWhenAnotherStreamStartsOnASecondWorker() throws Exception {
      assertStreamCleanup(sessions::stopStreamSession);
    }

    @Test
    @DisplayName(
        "Should end only the selected stream session when another stream starts on a second worker")
    void shouldEndOnlyTheSelectedStreamSessionWhenAnotherStreamStartsOnASecondWorker()
        throws Exception {
      assertStreamCleanup(sessions::stopStreamSessionAndForgetFailures);
    }

    private void assertStreamCleanup(Consumer<StreamSessionRegistration> endStream)
        throws Exception {
      var session = reg(fromProto(publishing.getStreamSessionId()));
      var lower =
          variantJob().toBuilder()
              .setStreamSessionId(publishing.getStreamSessionId())
              .setVariant(VariantSpec.newBuilder().setVariantLabel("480p"))
              .build();
      assertDeliveredToSecondWorker(lower);
      started(new FutureTask<>(() -> endStream.accept(session), null)).get(5, TimeUnit.SECONDS);
      var other = variantJob();
      sendToSecondWorker(other);
      assertThat(upload).isNotDone();

      store.release.countDown();
      upload.get(5, TimeUnit.SECONDS);
      assertThat(first.nextResponse().getStopVariant().getJobAttemptId())
          .isEqualTo(publishing.getJobAttemptId());
      assertThat(second.nextResponse().getStopVariant().getJobAttemptId())
          .isEqualTo(lower.getJobAttemptId());
      assertThat(second.nextResponse().getStartVariant().getJob()).isEqualTo(other);
      assertThat(sessions.isRunning(session, "720p")).isFalse();
      assertThat(sessions.isRunning(session, "480p")).isFalse();
      assertThat(sessions.isRunning(reg(fromProto(other.getStreamSessionId())), "720p")).isTrue();
    }

    private void assertDeliveredToSecondWorker(VariantJob job) throws Exception {
      sendToSecondWorker(job);
      assertThat(second.nextResponse().getStartVariant().getJob()).isEqualTo(job);
    }

    private void sendToSecondWorker(VariantJob job) throws Exception {
      assertThat(started(dispatch(free, job)).get(5, TimeUnit.SECONDS)).isTrue();
    }

    private FutureTask<Boolean> dispatch(ExecutionTargetId target, VariantJob job) {
      return new FutureTask<>(() ->
          sessions.dispatchTo(target, registered(job), Optional.empty())
              instanceof JobDispatch.Dispatched);
    }

    private static <T> FutureTask<T> started(FutureTask<T> task) {
      Thread.startVirtualThread(task);
      return task;
    }
  }

  // Each server instance runs its own worker sessions. The worker connects to every instance with
  // the same worker id, and only the worker counts its capacity across them.
  @Nested
  @DisplayName("Server instances that share one worker")
  class SharedWorker {

    private static final Duration BOUND = Duration.ofSeconds(5);
    private final WorkerSessionServer otherServer = new WorkerSessionServer(CONFIGURATION);
    private final SimpleMeterRegistry otherMeters = new SimpleMeterRegistry();
    private final WorkerSessions own = sessions();
    private final WorkerSessions other =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(CONFIGURATION)
            .listener(otherServer)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(otherMeters)
            .build();
    @TempDir Path sourceRoot;
    @TempDir Path subtitleRoot;

    @BeforeEach
    void startInstances() throws IOException {
      own.start();
      other.start();
    }

    @AfterEach
    void closeInstances() {
      own.close();
      other.close();
    }

    @Test
    @DisplayName(
        "Should stop only its own job attempt when another server instance runs a job attempt of"
            + " the same stream session on the same worker")
    void shouldStopOnlyItsOwnJobAttemptWhenAnotherInstanceRunsOneOfTheSameStreamSession()
        throws Exception {
      var ownChannel = workerChannel(server.port());
      var otherChannel = workerChannel(otherServer.port());
      try (var ownWorker = LoopbackWorker.registrar(own).register(ownChannel);
          var otherWorker = LoopbackWorker.registrar(other).register(otherChannel)) {
        var ownJob = variantJob();
        var otherJob =
            ownJob.toBuilder()
                .setJobId(toProto(UUID.randomUUID()))
                .setJobAttemptId(toProto(UUID.randomUUID()))
                .build();
        dispatchTo(own, ownWorker, ownJob);
        dispatchTo(other, otherWorker, otherJob);
        var streamSessionId = fromProto(ownJob.getStreamSessionId());
        var label = ownJob.getVariant().getVariantLabel();

        assertThat(
                own.stopVariant(reg(streamSessionId), label, fromProto(otherJob.getJobAttemptId())))
            .isFalse();
        own.stopStreamSession(reg(streamSessionId));

        assertThat(ownWorker.nextResponse().getStopVariant().getJobAttemptId())
            .isEqualTo(ownJob.getJobAttemptId());
        assertThat(other.isRunning(reg(streamSessionId), label)).isTrue();
        dispatchTo(other, otherWorker, variantJob());
      } finally {
        shutdown(ownChannel);
        shutdown(otherChannel);
      }
    }

    // The worker's next command shows that no other command, such as a stop, came before it.
    private void dispatchTo(WorkerSessions sessions, LoopbackWorker worker, VariantJob job)
        throws InterruptedException {
      assertThat(sessions.dispatchTo(worker.target(), registered(job), Optional.empty()))
          .isInstanceOf(JobDispatch.Dispatched.class);
      assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
    }

    @Test
    @DisplayName(
        "Should defer a probe and keep its unit free when the worker refuses it for lack of free"
            + " capacity while another server instance's probe runs there")
    void shouldDeferAProbeAndKeepItsUnitFreeWhenTheWorkerRefusesItWhileAnotherInstancesProbeRuns()
        throws Exception {
      try (var ownWorker = probeWorker(own, server.port());
          var otherWorker = probeWorker(other, otherServer.port())) {
        var running = dispatched(own.dispatchProbe(probeRequest()));
        assertThat(ownWorker.nextResponse().hasStartProbe()).isTrue();
        var refusedRequest = probeRequest();
        var refused = dispatched(other.dispatchProbe(refusedRequest));
        assertThat(otherWorker.nextResponse().getStartProbe().getRequest())
            .isEqualTo(refusedRequest);

        // The server answers the report after it counts the deferred probe.
        otherWorker
            .report(
                ProbeAttemptResult.newBuilder()
                    .setProbeAttemptId(refusedRequest.getProbeAttemptId())
                    .setProbeVersion(refusedRequest.getProbeVersion())
                    .setFailure(ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY)
                    .build())
            .get(BOUND.toSeconds(), TimeUnit.SECONDS);

        assertThat(refused.get(BOUND.toSeconds(), TimeUnit.SECONDS).getResult().getFailure())
            .isEqualTo(ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY);
        assertThat(
                otherMeters
                    .get("streamarr.probes.deferred")
                    .tag("reason", "no_free_capacity")
                    .counter()
                    .count())
            .isOne();
        var retried = probeRequest();
        assertThat(other.dispatchProbe(retried)).isInstanceOf(ProbeDispatch.Dispatched.class);
        assertThat(otherWorker.nextResponse().getStartProbe().getRequest()).isEqualTo(retried);
        assertThat(running).isNotDone();
      }
    }

    private static LoopbackProbeWorker probeWorker(WorkerSessions sessions, int port)
        throws Exception {
      return LoopbackProbeWorker.builder()
          .sessions(sessions)
          .port(port)
          .probeVersion(1)
          .availableSlots(1)
          .backgroundProbeCapacity(1)
          .subtitleExtractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
          .subtitleExtractionCapacity(1)
          .build();
    }

    @Test
    @DisplayName(
        "Should end a subtitle extraction untaken and keep its unit free when the worker refuses it"
            + " for lack of free capacity while another server instance's extraction runs there")
    void shouldEndASubtitleExtractionUntakenWhenTheWorkerRefusesItWhileAnotherInstancesRuns()
        throws Exception {
      try (var ownWorker = probeWorker(own, server.port());
          var otherWorker = probeWorker(other, otherServer.port());
          var running = BoundedTask.start(() -> extractor(own).extract(subtitleAttempt()))) {
        assertThat(ownWorker.nextResponse().hasStartSubtitleExtraction()).isTrue();
        var refusedAttempt = subtitleAttempt();
        try (var refused = BoundedTask.start(() -> extractor(other).extract(refusedAttempt))) {
          assertThat(otherWorker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          otherWorker
              .reportSubtitleExtraction(toProto(refusedAttempt.attemptId()))
              .finish(
                  attemptFailure(
                      SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY));

          assertThat(refused.await(BOUND)).isEmpty();
        }

        assertThat(
                other
                    .subtitleExtractionCapacity(
                        SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.TEXT_SUBTITLES)
                    .freeUnits())
            .isOne();
        assertThat(running.isDone()).isFalse();
      }
    }

    private RemoteSubtitleExtractor extractor(WorkerSessions sessions) {
      return RemoteSubtitleExtractor.builder()
          .sessions(sessions)
          .sourceNamespaceId(SOURCE_NAMESPACE_ID)
          .sourceRoot(sourceRoot)
          .documentStore(
              new SubtitleDocumentStore(
                  new SubtitleProperties(subtitleRoot.toString(), Duration.ofHours(1)),
                  new FakeServerSettingsRepository()))
          .build();
    }

    private SubtitleExtractionAttempt subtitleAttempt() throws IOException {
      var source = Files.createTempFile(sourceRoot, "film", ".mkv");
      return SubtitleExtractionAttempt.builder()
          .attemptId(UUID.randomUUID())
          .mediaFileId(UUID.randomUUID())
          .filepathUri(FilepathCodec.encode(source))
          .inputs(
              SubtitleExtractionInputs.builder()
                  .snapshot(SubtitleExtractionFixture.SNAPSHOT)
                  .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                  .tracks(List.of(SubtitleExtractionFixture.inFileTrack(3, 2).build()))
                  .build())
          .build();
    }
  }

  private TestWorkerConnection connectProbeWorker(
      WorkerSessions sessions, ManagedChannel channel, WorkerIdentity identity) {
    var responses = new LinkedBlockingQueue<EstablishWorkerSessionResponse>();
    var closed = new CompletableFuture<Void>();
    var requests =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .establishWorkerSession(new QueuedResponseObserver(responses, closed));
    var registration = registration(identity).toBuilder();
    registration
        .getRegistrationBuilder()
        .setAvailableSlots(2)
        .setBackgroundProbeCapacity(1)
        .setKeyframePacketScanCapacity(1);
    registration.getRegistrationBuilder().getCapabilitiesBuilder().addProbeVersions(1);
    var request = registration.build();
    requests.onNext(request);
    return new TestWorkerConnection(
        requests, responses, closed, sessions, request.getRegistration());
  }

  @Test
  @DisplayName(
      "Should dispatch a replacement probe when the superseded segment publication is blocked")
  void shouldDispatchReplacementProbeWhenSupersededSegmentPublicationIsBlocked() throws Exception {
    var segmentStore = new PausedPublicationStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());
      var identity = workerIdentity(UUID.randomUUID());
      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        var worker = connectProbeWorker(sessions, channel, identity);
        var session = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().hasStartVariant()).isTrue();
        var request =
            ProbeRequest.newBuilder()
                .setProbeAttemptId(toProto(UUID.randomUUID()))
                .setProbeVersion(1)
                .setSource(job.getSource())
                .build();
        var superseded = dispatched(sessions.dispatchProbe(request));
        assertThat(worker.nextResponse().hasStartProbe()).isTrue();
        var bytes = ByteString.copyFromUtf8("segment").toByteArray();
        var metadata =
            segmentMetadata(session, identity, job).setContentLengthBytes(bytes.length).build();
        var upload = upload(channel, metadata, bytes);
        try {
          assertThat(segmentStore.entered.await(5, TimeUnit.SECONDS)).isTrue();
          var replacement =
              connectProbeWorker(sessions, channel, workerIdentity(UUID.randomUUID()));
          assertThat(replacement.nextResponse().hasSessionAccepted()).isTrue();
          assertThatThrownBy(() -> superseded.get(5, TimeUnit.SECONDS))
              .isInstanceOf(ExecutionException.class)
              .hasCauseInstanceOf(ProbeExecutionException.class);

          var dispatched = executor.submit(() -> sessions.dispatchProbe(request));
          var pending = dispatched(dispatched.get(5, TimeUnit.SECONDS));

          assertThat(replacement.nextResponse().getStartProbe().getRequest())
              .as("The replacement session must receive the same attempt")
              .isEqualTo(request);
          assertThat(pending).as("The replacement probe must wait for its worker").isNotDone();
          assertThat(upload)
              .as("The superseded segment publication must still be held")
              .isNotDone();
        } finally {
          segmentStore.release.countDown();
        }

        upload.get(5, TimeUnit.SECONDS);
      } finally {
        segmentStore.release.countDown();
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should cancel a probe during publication and keep playback when the worker acknowledges")
  void shouldCancelProbeDuringPublicationWhenWorkerAcknowledges() throws Exception {
    var segmentStore = new PausedPublicationStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());
      var identity = workerIdentity(UUID.randomUUID());
      try (var executor = Executors.newVirtualThreadPerTaskExecutor();
          var worker = connectProbeWorker(sessions, channel, identity)) {
        var session = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().hasStartVariant()).isTrue();
        var request = probeRequest();
        var pending = dispatched(sessions.dispatchProbe(request));
        assertThat(worker.nextResponse().getStartProbe().getRequest()).isEqualTo(request);
        var bytes = ByteString.copyFromUtf8("segment").toByteArray();
        var metadata =
            segmentMetadata(session, identity, job).setContentLengthBytes(bytes.length).build();
        var upload = upload(channel, metadata, bytes);
        try {
          assertThat(segmentStore.entered.await(5, TimeUnit.SECONDS)).isTrue();
          assertThat(executor.submit(() -> pending.cancel(true)).get(3, TimeUnit.SECONDS)).isTrue();
          var cancel = worker.nextResponse().getCancelProbe();
          assertThat(cancel.getProbeAttemptId()).isEqualTo(request.getProbeAttemptId());
          assertThat(cancel.getTarget()).isEqualTo(identity);
          worker.send(
              EstablishWorkerSessionRequest.newBuilder()
                  .setProbeAttemptEndedWithoutReport(
                      ProbeAttemptEndedWithoutReport.newBuilder()
                          .setProbeAttemptId(request.getProbeAttemptId()))
                  .build());

          var grace = serverConfigurationBuilder().build().probeCancellationTimeout();
          assertThat(grace).isEqualTo(Duration.ofSeconds(5));
          await()
              .during(grace.plusMillis(500))
              .atMost(9, TimeUnit.SECONDS)
              .until(() -> sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID));
          assertThat(worker.closed()).isNotDone();
          assertThat(upload).isNotDone();
        } finally {
          segmentStore.release.countDown();
        }

        upload.get(5, TimeUnit.SECONDS);
        assertThat(sessions.probeCapacity(SOURCE_NAMESPACE_ID, 1).runningProbes()).isZero();
        assertThat(sessions.isRunning(reg(fromProto(job.getStreamSessionId())), "720p")).isTrue();
        assertThat(worker.responses()).isEmpty();
      } finally {
        segmentStore.release.countDown();
        shutdown(channel);
      }
    }
  }

  private enum SessionEnd {
    DISCONNECTED,
    REPLACED,
    TIMED_OUT
  }

  private static final class PausedPublicationStore extends FakeSegmentStore {

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      var prepared = super.prepareSegment(registration, segmentName);
      return new ForwardingPreparedSegment(prepared) {
        @Override
        public SegmentPublication publish() {
          entered.countDown();
          try {
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
          } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
          }

          return prepared.publish();
        }
      };
    }
  }

  @Test
  @DisplayName("Should deliver a typed probe result when a capable worker replies over mutual TLS")
  void shouldDeliverTypedProbeResultWhenCapableWorkerRepliesOverMutualTls() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try {
        var responses = new LinkedBlockingQueue<EstablishWorkerSessionResponse>();
        var closed = new CompletableFuture<Void>();
        var session =
            TranscodeWorkerServiceGrpc.newStub(channel)
                .establishWorkerSession(new QueuedResponseObserver(responses, closed));
        var registration = registration(AUTHENTICATED_WORKER_ID).toBuilder();
        registration
            .getRegistrationBuilder()
            .setBackgroundProbeCapacity(1)
            .setKeyframePacketScanCapacity(1);
        registration.getRegistrationBuilder().getCapabilitiesBuilder().addProbeVersions(2);
        session.onNext(registration.build());
        var accepted = responses.poll(5, TimeUnit.SECONDS);
        assertThat(accepted)
            .isNotNull()
            .satisfies(response -> assertThat(response.hasSessionAccepted()).isTrue());
        var request =
            ProbeRequest.newBuilder()
                .setProbeAttemptId(toProto(UUID.randomUUID()))
                .setProbeVersion(2)
                .setSource(variantJob().getSource())
                .build();

        var pending = dispatched(sessions.dispatchProbe(request));

        var command = responses.poll(5, TimeUnit.SECONDS);
        assertThat(command).isNotNull();
        assertThat(command.getStartProbe().getRequest()).isEqualTo(request);
        assertThat(command.getStartProbe().getTarget())
            .isEqualTo(registration.getRegistration().getWorker());
        var result =
            ProbeAttemptResult.newBuilder()
                .setProbeAttemptId(request.getProbeAttemptId())
                .setProbeVersion(2)
                .setFailure(ProbeFailure.PROBE_FAILURE_NO_VIDEO_STREAM)
                .build();
        WorkerProbeReporter.builder()
            .channel(channel)
            .workerSessionId(accepted.getSessionAccepted().getWorkerSessionId())
            .worker(registration.getRegistration().getWorker())
            .build()
            .report(result);

        assertThat(pending.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(result);
        assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should keep a worker's running variant when the worker reports the keyframe positions of a long source")
  void shouldKeepWorkersRunningVariantWhenWorkerReportsKeyframePositionsOfLongSource()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try {
        var identity = workerIdentity(UUID.randomUUID());
        var worker = connectProbeWorker(sessions, channel, identity);
        var accepted = worker.nextResponse();
        assertThat(accepted.hasSessionAccepted()).isTrue();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().hasStartVariant()).isTrue();
        var request =
            ProbeRequest.newBuilder()
                .setProbeAttemptId(toProto(UUID.randomUUID()))
                .setProbeVersion(1)
                .setSource(job.getSource())
                .build();
        var pending = dispatched(sessions.dispatchProbe(request));
        assertThat(worker.nextResponse().getStartProbe().getRequest()).isEqualTo(request);
        var result =
            ProbeAttemptResult.newBuilder()
                .setProbeAttemptId(request.getProbeAttemptId())
                .setProbeVersion(1)
                .setMedia(
                    ProbeMediaInfo.newBuilder()
                        .setKeyframes(
                            ProbeKeyframes.newBuilder()
                                .setPositions(
                                    KeyframePositions.newBuilder()
                                        .setTimeBaseNumerator(1)
                                        .setTimeBaseDenominator(90_000)
                                        .setSource(
                                            KeyframePositionSource
                                                .KEYFRAME_POSITION_SOURCE_PACKET_SCAN)
                                        .setKeyframeCount(LONG_SOURCE_KEYFRAME_COUNT))))
                .build();

        var widestTimes =
            Collections.nCopies(LONG_SOURCE_KEYFRAME_COUNT, WIDEST_KEYFRAME_TIME_DELTA);
        WorkerProbeReporter.builder()
            .channel(channel)
            .workerSessionId(accepted.getSessionAccepted().getWorkerSessionId())
            .worker(identity)
            .build()
            .report(
                ProbeAttemptReport.newBuilder()
                    .setResult(result)
                    .addAllKeyframePresentationTimeDeltas(widestTimes)
                    .addAllKeyframeDecodeTimeDeltas(widestTimes)
                    .build());

        assertThat(pending.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(result);
        assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
        assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID))
            .as("the running variant must keep its slot")
            .isEqualTo(1);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should accept a worker session when its registration takes exactly the contract's session"
          + " message limit")
  void shouldAcceptWorkerSessionWhenItsRegistrationTakesExactlyTheContractsSessionMessageLimit()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try {
        var registration =
            sessionMessageOfSize(
                SESSION_MESSAGE_LIMIT_BYTES,
                encoder ->
                    registration(
                        workerIdentity(UUID.randomUUID()),
                        WorkerCapabilities.newBuilder()
                            .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                            .addVideoEncoders(encoder)
                            .build()));

        try (var worker = connect(sessions, channel, registration)) {
          assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
          assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
        }
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should end the worker's session when one of its session messages exceeds the contract's"
          + " limit by one byte")
  void shouldEndWorkersSessionWhenOneOfItsSessionMessagesExceedsTheContractsLimitByOneByte()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try {
        var worker = connectProbeWorker(sessions, channel, workerIdentity(UUID.randomUUID()));
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var request = probeRequest();
        var pending = dispatched(sessions.dispatchProbe(request));
        assertThat(worker.nextResponse().getStartProbe().getRequest()).isEqualTo(request);

        worker.send(
            sessionMessageOfSize(
                SESSION_MESSAGE_LIMIT_BYTES + 1,
                encoder ->
                    EstablishWorkerSessionRequest.newBuilder()
                        .setVideoEncodersChanged(
                            VideoEncodersChanged.newBuilder().addVideoEncoders(encoder))
                        .build()));

        assertThatThrownBy(worker::awaitClosed)
            .as("The server must end the session call")
            .isInstanceOf(ExecutionException.class);
        assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(ProbeExecutionException.class);
        assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  private static ProbeRequest probeRequest() {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(1)
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey("movie.mkv"))
        .build();
  }

  // Pads the name of one encoder, which the contract does not bound, until the session message
  // that lists the encoder takes exactly the given number of bytes.
  private static EstablishWorkerSessionRequest sessionMessageOfSize(
      int bytes, Function<WorkerVerifiedVideoEncoder, EstablishWorkerSessionRequest> listing) {
    var padding = 0;
    for (var attempt = 0; attempt < 3; attempt++) {
      var message =
          listing.apply(
              softwareEncoder(
                  VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264" + "a".repeat(padding)));
      if (message.getSerializedSize() == bytes) {
        return message;
      }

      padding += bytes - message.getSerializedSize();
    }

    throw new AssertionError("No session message encodes to exactly " + bytes + " bytes");
  }

  @Test
  @DisplayName(
      "Should register a worker whose reported identity matches its claimed identity when handling a worker session")
  void shouldRegisterWorkerWhoseReportedIdentityMatchesItsClaimedIdentityWhenHandlingWorkerSession()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var response = register(channel, AUTHENTICATED_WORKER_ID).get(5, TimeUnit.SECONDS);

        assertThat(response.hasSessionAccepted()).isTrue();
        assertThat(response.getSessionAccepted().hasWorkerSessionId()).isTrue();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName("Should enforce the worker session server lifecycle when server state changes")
  void shouldEnforceLifecycleWhenServerStateChanges() throws Exception {
    try (var sessions = sessions()) {
      assertThatThrownBy(() -> sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Worker session server is not started");
      assertThatThrownBy(server::port)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Worker session server is not started");
      sessions.close();

      sessions.start();

      assertThat(server.port()).isPositive();
      assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
      assertThatThrownBy(sessions::start)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Worker session server is already started");
      sessions.close();
      assertThatThrownBy(server::port)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Worker session server is not started");
    }
  }

  @Test
  @DisplayName("Should reject configuration when worker session server settings are invalid")
  void shouldRejectConfigurationWhenWorkerSessionServerSettingsAreInvalid() {
    var negativePort = serverConfigurationBuilder().port(-1);
    var excessivePort = serverConfigurationBuilder().port(65_536);
    var blankAddress = serverConfigurationBuilder().address(" ");
    var nullAddress = serverConfigurationBuilder();

    assertThatThrownBy(negativePort::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Worker session port must be between 0 and 65535");
    assertThatThrownBy(excessivePort::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Worker session port must be between 0 and 65535");
    assertThatThrownBy(() -> nullAddress.address(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(blankAddress::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Worker session address is required");
  }

  @Test
  @DisplayName(
      "Should reject a reported worker identity that differs from its claimed identity when handling a worker session")
  void
      shouldRejectReportedWorkerIdentityThatDiffersFromItsClaimedIdentityWhenHandlingWorkerSession()
          throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var response = register(channel, UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"));

        assertUploadRejected(response, Status.Code.PERMISSION_DENIED);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject a worker that omits its identity header when handling a worker session")
  void shouldRejectWorkerThatOmitsItsIdentityHeaderWhenHandlingWorkerSession() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = unauthenticatedChannel(server.port());

      try {
        var response = register(channel, AUTHENTICATED_WORKER_ID);

        assertUploadRejected(response, Status.Code.UNAUTHENTICATED);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject a worker session that does not begin with registration when handling a worker session")
  void shouldRejectWorkerSessionThatDoesNotBeginWithRegistrationWhenHandlingWorkerSession()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var response =
            send(
                channel,
                EstablishWorkerSessionRequest.newBuilder()
                    .setJobAttemptCompleted(
                        JobAttemptCompleted.newBuilder()
                            .setJobAttemptId(toProto(UUID.randomUUID())))
                    .build());

        assertUploadRejected(response, Status.Code.INVALID_ARGUMENT);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should dispatch a variant job to a registered worker when handling a worker session")
  void shouldDispatchVariantJobToRegisteredWorkerWhenHandlingWorkerSession() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var job = variantJob();

        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

        var command = worker.nextResponse().getStartVariant();
        assertThat(command.getTarget().getWorkerId()).isEqualTo(toProto(AUTHENTICATED_WORKER_ID));
        assertThat(command.getJob()).isEqualTo(job);
      } finally {
        shutdown(channel);
      }
    }
  }

  @ParameterizedTest(name = "first worker lists {0}")
  @MethodSource("incompleteDav1Support")
  @DisplayName("Should send a dav1 copy only when the worker lists planned output and dav1")
  void shouldSendADav1CopyOnlyWhenTheWorkerListsPlannedOutputAndDav1(
      List<VideoCopyFeature> incomplete) throws Exception {
    var limited =
        capabilities(SOURCE_NAMESPACE_ID).toBuilder().addAllVideoCopyFeatures(incomplete).build();
    try (var sessions = sessions()) {
      sessions.start();
      var executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
      var request = dav1Copy();
      var firstChannel = workerChannel(server.port());
      try {
        var first =
            connect(
                sessions, firstChannel, registration(workerIdentity(UUID.randomUUID()), limited));
        assertThat(first.nextResponse().hasSessionAccepted()).isTrue();
        assertThatThrownBy(() -> executor.start(request)).isInstanceOf(TranscodeException.class);

        assertDav1CopyReachesEligibleWorker(sessions, executor, request);

        first.close();
        first.awaitClosed();
        assertThat(first.responses()).isEmpty();
      } finally {
        shutdown(firstChannel);
      }
    }
  }

  static Stream<List<VideoCopyFeature>> incompleteDav1Support() {
    return Stream.of(
        List.of(VideoCopyFeature.VIDEO_COPY_FEATURE_DVH1_SAMPLE_ENTRY),
        List.of(
            VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT,
            VideoCopyFeature.VIDEO_COPY_FEATURE_DVH1_SAMPLE_ENTRY),
        List.of(VideoCopyFeature.VIDEO_COPY_FEATURE_DAV1_SAMPLE_ENTRY));
  }

  private void assertDav1CopyReachesEligibleWorker(
      WorkerSessions sessions, RemoteTranscodeExecutor executor, TranscodeRequest request)
      throws Exception {
    var supported =
        capabilities(SOURCE_NAMESPACE_ID).toBuilder()
            .addVideoCopyFeatures(VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT)
            .addVideoCopyFeatures(VideoCopyFeature.VIDEO_COPY_FEATURE_DAV1_SAMPLE_ENTRY)
            .build();
    var workerId = UUID.randomUUID();
    var eligible = workerIdentity(workerId, UUID.randomUUID());
    var channel = plaintextChannelBuilder(server.port(), workerId).build();
    try (var worker = connect(sessions, channel, registration(eligible, supported))) {
      assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
      var handle = executor.start(request);
      var command = worker.nextResponse().getStartVariant();
      assertThat(command.getTarget()).isEqualTo(eligible);
      assertThat(fromProto(command.getJob().getJobAttemptId())).isEqualTo(handle.attemptId());
      var video = command.getJob().getDecision().getVideo();
      assertThat(video.getMode()).isEqualTo(VideoMode.VIDEO_MODE_COPY);
      assertThat(video.getCodecFamily()).isEqualTo(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1);
      assertThat(video.getCodecString()).isEqualTo("dav1.10.07");
      assertThat(video.getDolbyVisionOutput().getSampleEntry())
          .isEqualTo(DolbyVisionSampleEntry.DOLBY_VISION_SAMPLE_ENTRY_DAV1);
    } finally {
      shutdown(channel);
    }
  }

  private static TranscodeRequest dav1Copy() {
    var source =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .codecFamily(Optional.of(ProbedCodecFamily.AV1))
            .codecString(Optional.of("av01.0.08M.10"))
            .bitDepth(OptionalInt.of(10))
            .dynamicRange(
                new VideoDynamicRange(
                    CompatibleBase.NONE,
                    Presence.ABSENT,
                    new DolbyVision.Present(Optional.empty(), Presence.PRESENT)))
            .build();
    return TranscodeRequest.builder()
        .registration(reg(UUID.randomUUID()))
        .sourcePath(Path.of("/media/movie.mkv"))
        .encoderPreset(Optional.of(EncoderPreset.FASTER))
        .transcodeDecision(
            StreamSessionFixture.remuxDecisionBuilder()
                .videoCodecFamily("av1")
                .videoSource(Optional.of(source))
                .videoDolbyVisionOutput(
                    Optional.of(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_10_0, 7)))
                .build())
        .build();
  }

  @ParameterizedTest
  @CsvSource({
    "BURN_IN,SUBTITLE_MODE_BURN_IN",
    "SIDECAR,SUBTITLE_MODE_SIDECAR",
    "HLS,SUBTITLE_MODE_HLS",
    "EMBED,SUBTITLE_MODE_EMBED"
  })
  @DisplayName("Should preserve subtitle selection when dispatching a remote transcode")
  void shouldPreserveSubtitleSelectionWhenDispatchingRemoteTranscode(
      SubtitleMode mode, String wireMode) throws Exception {
    var decision =
        fullTranscodeH264Decision()
            .subtitleDecision(
                subtitleSelection().mode(mode).codec("srt").streamIndex(2).language("eng").build())
            .build();
    var request =
        TranscodeRequest.builder()
            .registration(reg(UUID.randomUUID()))
            .sourcePath(Path.of("/media/movie.mkv"))
            .transcodeDecision(decision)
            .encoderPreset(Optional.of(EncoderPreset.FASTER))
            .build();

    var dispatched = dispatchThroughRemoteExecutor(request);

    var job = dispatched.job();
    assertThat(fromProto(job.getJobAttemptId())).isEqualTo(dispatched.handle().attemptId());
    var subtitle = job.getDecision().getSubtitle();
    assertThat(subtitle.getMode().name()).isEqualTo(wireMode);
    assertThat(subtitle.getCodec()).isEqualTo("srt");
    assertThat(subtitle.hasStreamIndex()).isTrue();
    assertThat(subtitle.getStreamIndex()).isEqualTo(2);
    assertThat(subtitle.getLanguage()).isEqualTo("eng");
  }

  @Test
  @DisplayName(
      "Should advertise the variant's media segment count to the worker when dispatching a remote transcode")
  void shouldAdvertiseVariantMediaSegmentCountToWorkerWhenDispatchingRemoteTranscode()
      throws Exception {
    var request =
        TranscodeRequest.builder()
            .registration(reg(UUID.randomUUID()))
            .sourcePath(Path.of("/media/movie.mkv"))
            .transcodeDecision(fullTranscodeH264Decision().build())
            .targetSegmentDuration(6)
            .startSequenceNumber(2)
            .mediaSegmentCount(1200)
            .encoderPreset(Optional.of(EncoderPreset.FASTER))
            .build();

    var execution = dispatchThroughRemoteExecutor(request).job().getExecution();

    assertThat(execution.getStartSequenceNumber()).isEqualTo(2);
    assertThat(execution.getMediaSegmentCount()).isEqualTo(1200);
  }

  @Builder(builderMethodName = "subtitleSelection")
  private static SubtitleDecision subtitleDecision(
      SubtitleMode mode, String codec, int streamIndex, String language) {
    return new SubtitleDecision(
        mode, Optional.of(codec), OptionalInt.of(streamIndex), Optional.of(language));
  }

  private static TranscodeDecision.TranscodeDecisionBuilder fullTranscodeH264Decision() {
    return TranscodeDecision.builder()
        .transcodeMode(TranscodeMode.FULL_TRANSCODE)
        .videoCodecFamily("h264")
        .audioDecision(AudioDecision.stereoAac())
        .subtitleDecision(SubtitleDecision.exclude())
        .videoSource(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .frameRateRule(
                        VideoPlaybackFactsFixture.declaredRateRule(new Fraction(2_997, 125)))
                    .build()));
  }

  private DispatchedJob dispatchThroughRemoteExecutor(TranscodeRequest request) throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));

        var handle = executor.start(request);

        return new DispatchedJob(handle, worker.nextResponse().getStartVariant().getJob());
      } finally {
        shutdown(channel);
      }
    }
  }

  private record DispatchedJob(TranscodeHandle handle, VariantJob job) {}

  @Test
  @DisplayName("Should stop dispatching when the worker connection closes")
  void shouldStopDispatchingWhenWorkerConnectionCloses() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID);
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();

        worker.close();
        worker.awaitClosed();

        assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isEmpty();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should fence a replaced worker connection without removing its replacement when handling a worker session")
  void shouldFenceReplacedWorkerConnectionWithoutRemovingItsReplacementWhenHandlingWorkerSession()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var first = connect(sessions, channel, AUTHENTICATED_WORKER_ID);
        assertThat(first.nextResponse().hasSessionAccepted()).isTrue();
        var replacement = connect(sessions, channel, AUTHENTICATED_WORKER_ID);
        assertThat(replacement.nextResponse().hasSessionAccepted()).isTrue();

        assertUploadRejected(first::awaitClosed, Status.Code.ABORTED);
        var job = variantJob();

        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(replacement.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        replacement.close();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should send no AV1 job to a worker that registers without an AV1 encoder when dispatching a remote transcode")
  void shouldSendNoAv1JobToWorkerThatRegistersWithoutAv1EncoderWhenDispatchingRemoteTranscode()
      throws Exception {
    var capabilities =
        capabilities(SOURCE_NAMESPACE_ID).toBuilder()
            .addVideoEncoders(softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "libx265"))
            .build();
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try (var worker =
          connect(
              sessions,
              channel,
              registration(
                  workerIdentity(AUTHENTICATED_WORKER_ID, UUID.randomUUID()), capabilities))) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
        var av1Request = encodeRequest(fullTranscodeH264Decision().videoCodecFamily("av1"));
        var h264Request = encodeRequest(fullTranscodeH264Decision());

        assertThat(executor.encoders(FREE_NOW).codecFamilies())
            .containsExactlyInAnyOrder("h264", "hevc");
        assertThat(
                executor.availableSlots(
                    VariantRequirements.initial(h264Request.transcodeDecision())))
            .isPositive();
        assertThat(
                executor.executionTargets(
                    VariantRequirements.initial(h264Request.transcodeDecision())))
            .hasSize(1);
        assertThatThrownBy(() -> executor.start(av1Request)).isInstanceOf(TranscodeException.class);
        executor.start(h264Request);

        var decision = worker.nextResponse().getStartVariant().getJob().getDecision();

        assertThat(decision.getVideoCodecFamily()).isEmpty();
        assertThat(decision.getVideo().getCodecFamily())
            .as("the codec family of the first job that reaches the worker")
            .isEqualTo(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should keep a replacement attempt on the chosen encoder backend when another worker advertises a different H.264 backend")
  void
      shouldKeepReplacementAttemptOnChosenEncoderBackendWhenAnotherWorkerAdvertisesDifferentH264Backend()
          throws Exception {
    var nvencWorkerId = UUID.randomUUID();
    var nvencCapabilities =
        WorkerCapabilities.newBuilder()
            .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
            .addVideoEncoders(
                keyframeVerifiedHardwareEncoder(
                    VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"))
            .build();
    try (var sessions = sessions()) {
      sessions.start();
      var libx264Channel = workerChannel(server.port());
      var nvencChannel = plaintextChannelBuilder(server.port(), nvencWorkerId).build();

      try (var libx264Worker = connect(sessions, libx264Channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(libx264Worker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
        var runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
        var decision = StreamSessionFixture.fullTranscodeDecision("h264");
        var chosen =
            new VariantEncoder(
                executor.encoders(FREE_NOW).preferredFor(decision).orElseThrow(),
                EncoderPreset.FASTER);
        var session =
            StreamSessionFixture.defaultSessionBuilder()
                .transcodeDecision(decision)
                .variantEncoders(Map.of(StreamSession.defaultVariant(), chosen))
                .build();
        runtimeRegistry.register(session);
        var lifecycle =
            StreamingRigFixture.streamingRigBuilder()
                .transcodeExecutor(executor)
                .segmentStore(new FakeSegmentStore())
                .properties(StreamingProperties.builder().build())
                .runtimeRegistry(runtimeRegistry)
                .build()
                .lifecycle();
        lifecycle.startListedVariant(session, firstListedVariant(session));
        var initial = libx264Worker.nextResponse().getStartVariant().getJob();

        try (var nvencWorker =
            connect(
                sessions,
                nvencChannel,
                registration(
                    workerIdentity(nvencWorkerId, UUID.randomUUID()), nvencCapabilities))) {
          assertThat(nvencWorker.nextResponse().hasSessionAccepted()).isTrue();
          libx264Worker.send(
              EstablishWorkerSessionRequest.newBuilder()
                  .setJobAttemptFailed(
                      JobAttemptFailed.newBuilder()
                          .setJobAttemptId(initial.getJobAttemptId())
                          .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED))
                  .build());
          await()
              .atMost(5, TimeUnit.SECONDS)
              .until(() ->
                  !executor.isRunning(session.getRegistration(), StreamSession.defaultVariant()));

          var recovery =
              lifecycle
                  .recoverResolved(
                      earliestArrivingSegmentRequestBuilder()
                          .registration(session.getRegistration())
                          .segmentName("segment0.m4s")
                          .build())
                  .result();

          assertThat(recovery).isEqualTo(RecoveryResult.WAITING);
          var replacement = libx264Worker.nextResponse().getStartVariant().getJob();
          assertThat(replacement.getJobAttemptId()).isNotEqualTo(initial.getJobAttemptId());
          assertThat(fromProto(replacement.getJobAttemptId()))
              .isEqualTo(session.getHandle().orElseThrow().attemptId());

          lifecycle
              .recoverResolved(
                  earliestArrivingSegmentRequestBuilder()
                      .registration(session.getRegistration())
                      .segmentName("segment100.m4s")
                      .build())
              .result();

          assertThat(libx264Worker.nextResponse().hasStopVariant()).isTrue();
          assertThat(
                  libx264Worker
                      .nextResponse()
                      .getStartVariant()
                      .getJob()
                      .getExecution()
                      .getStartSequenceNumber())
              .as("the relocation's job attempt")
              .isEqualTo(100);
          assertThat(nvencWorker.responses()).isEmpty();
        }
      } finally {
        shutdown(libx264Channel);
        shutdown(nvencChannel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should send the replacement attempt to the next worker and keep the refusing worker's try"
          + " when a worker refuses an encode at its maximum number of encodes")
  void shouldSendTheReplacementAttemptToTheNextWorkerWhenAWorkerRefusesAnEncodeAtItsMaximum()
      throws Exception {
    var otherId = UUID.randomUUID();
    try (var sessions = sessions()) {
      sessions.start();
      var firstChannel = workerChannel(server.port());
      var secondChannel = plaintextChannelBuilder(server.port(), otherId).build();
      try (var first = LoopbackWorker.registrar(sessions).register(firstChannel);
          var second = LoopbackWorker.registrar(sessions).register(secondChannel, otherId, 8)) {
        var recovery = new EncodeRecovery(sessions, List.of(first, second));
        recovery.end(recovery.start(), JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
        var refused = recovery.replace();
        recovery.end(refused, JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
        var next = recovery.replace();
        assertThat(next.worker()).isNotSameAs(refused.worker());
        recovery.end(next, JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);

        assertThat(recovery.replace().worker()).isSameAs(refused.worker());
      } finally {
        shutdown(firstChannel);
        shutdown(secondChannel);
      }
    }
  }

  private record RunningJob(LoopbackWorker worker, VariantJob job) {}

  // Recovers one encoded variant through the remote executor and finds the worker of each job.
  private static final class EncodeRecovery {

    private static final String VARIANT = StreamSession.defaultVariant();
    private final WorkerSessions sessions;
    private final List<LoopbackWorker> workers;
    private final RemoteTranscodeExecutor executor;
    private final ProducerLifecycleService lifecycle;
    private final StreamSession session;

    private EncodeRecovery(WorkerSessions sessions, List<LoopbackWorker> workers) {
      this.sessions = sessions;
      this.workers = workers;
      executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
      var runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
      var decision = StreamSessionFixture.fullTranscodeDecision("h264");
      var chosen =
          new VariantEncoder(
              executor.encoders(FREE_NOW).preferredFor(decision).orElseThrow(),
              EncoderPreset.FASTER);
      session =
          StreamSessionFixture.defaultSessionBuilder()
              .transcodeDecision(decision)
              .variantEncoders(Map.of(VARIANT, chosen))
              .build();
      runtimeRegistry.register(session);
      lifecycle =
          StreamingRigFixture.streamingRigBuilder()
              .transcodeExecutor(executor)
              .segmentStore(new FakeSegmentStore())
              .properties(StreamingProperties.builder().build())
              .runtimeRegistry(runtimeRegistry)
              .build()
              .lifecycle();
    }

    private RunningJob start() throws InterruptedException {
      lifecycle.startListedVariant(session, firstListedVariant(session));
      return running();
    }

    private RunningJob replace() throws InterruptedException {
      var request =
          earliestArrivingSegmentRequestBuilder()
              .registration(session.getRegistration())
              .segmentName("segment0.m4s")
              .build();
      assertThat(lifecycle.recoverResolved(request).result()).isEqualTo(RecoveryResult.WAITING);
      return running();
    }

    // The end of a job attempt wakes the requests held on its variant once the server handled it.
    private void end(RunningJob running, JobAttemptFailure failure) throws InterruptedException {
      try (var wake = sessions.heldSegmentRequests().nextWake(session.getRegistration(), VARIANT)) {
        running.worker().reportFailed(running.job(), failure);
        assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      }
    }

    private RunningJob running() throws InterruptedException {
      var target =
          executor.runningExecutionTarget(session.getRegistration(), VARIANT).orElseThrow();
      var worker =
          workers.stream().filter(each -> each.target().equals(target)).findFirst().orElseThrow();
      var job = worker.nextJobs(1).getFirst();
      assertThat(fromProto(job.getJobAttemptId()))
          .isEqualTo(session.getVariantHandle(VARIANT).orElseThrow().attemptId());
      return new RunningJob(worker, job);
    }
  }

  @Test
  @DisplayName(
      "Should refuse a targeted start when the target does not advertise the request's pinned encoder")
  void shouldRefuseTargetedStartWhenTargetDoesNotAdvertiseRequestsPinnedEncoder() throws Exception {
    var nvencCapabilities =
        WorkerCapabilities.newBuilder()
            .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
            .addVideoEncoders(
                keyframeVerifiedHardwareEncoder(
                    VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"))
            .build();
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try (var nvencWorker =
          connect(
              sessions,
              channel,
              registration(
                  workerIdentity(AUTHENTICATED_WORKER_ID, UUID.randomUUID()), nvencCapabilities))) {
        assertThat(nvencWorker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
        var pinnedRequest =
            TranscodeRequest.builder()
                .registration(reg(UUID.randomUUID()))
                .sourcePath(Path.of("/media/movie.mkv"))
                .transcodeDecision(fullTranscodeH264Decision().build())
                .encoderPreset(Optional.of(EncoderPreset.FASTER))
                .pinnedEncoder(Optional.of(WorkerVerifiedEncoderFixture.libx264()))
                .build();
        var nvencTarget =
            executor
                .executionTargets(VariantRequirements.initial(pinnedRequest.transcodeDecision()))
                .iterator()
                .next();

        assertThat(executor.start(pinnedRequest, nvencTarget))
            .isEqualTo(new TargetedStart.Refused(StartRefusal.INCOMPATIBLE));

        assertThat(nvencWorker.responses()).isEmpty();
      } finally {
        shutdown(channel);
      }
    }
  }

  private static TranscodeRequest encodeRequest(
      TranscodeDecision.TranscodeDecisionBuilder decision) {
    return TranscodeRequest.builder()
        .registration(reg(UUID.randomUUID()))
        .sourcePath(Path.of("/media/movie.mkv"))
        .transcodeDecision(decision.build())
        .encoderPreset(Optional.of(EncoderPreset.FASTER))
        .build();
  }

  @Test
  @DisplayName(
      "Should decline dispatch until a worker connects that can run the variant when no worker is"
          + " connected")
  void shouldDeclineDispatchUntilAWorkerConnectsThatCanRunTheVariantWhenNoWorkerIsConnected()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();

      assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isEmpty();
      var channel = workerChannel(server.port());
      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var job = variantJob();

        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName("Should decline dispatch when the worker cannot access the source namespace")
  void shouldDeclineDispatchWhenWorkerCannotAccessSourceNamespace() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try (var worker =
          connect(
              sessions,
              channel,
              registration(
                  workerIdentity(AUTHENTICATED_WORKER_ID, UUID.randomUUID()), UUID.randomUUID()))) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
        assertThat(executor.isHealthy()).isFalse();
        assertThat(executor.availableSlots()).isZero();

        assertThat(sessions.dispatch(registered(variantJob()), Optional.empty())).isEmpty();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName("Should retain verified encoder families when the worker has no free slot")
  void shouldRetainVerifiedEncoderFamiliesWhenTheWorkerHasNoFreeSlot() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
        var available = executor.encoders(FREE_NOW);
        assertThat(available.codecFamilies()).containsExactly("h264");
        executor.start(encodeRequest(fullTranscodeH264Decision()));
        assertThat(worker.nextResponse().hasStartVariant()).isTrue();

        assertThat(executor.encoders(FREE_NOW).codecFamilies()).isEmpty();
        assertThat(executor.encoders(VERIFIED)).isEqualTo(available);
        assertThat(executor.verifiedVideoCodecFamiliesByWorker())
            .containsExactly(
                new WorkerVerifiedCodecFamilies(AUTHENTICATED_WORKER_ID, Set.of("h264")));
      } finally {
        shutdown(channel);
      }
    }
  }

  // The stream session tells "no connected worker" apart from "connected workers without a
  // verified encoder" by whether the read lists any worker at all.
  @Test
  @DisplayName("Should list no worker when no connected worker can access the source")
  void shouldListNoWorkerWhenNoConnectedWorkerCanAccessTheSource() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      assertThat(sessions.verifiedVideoCodecFamiliesByWorker(SOURCE_NAMESPACE_ID)).isEmpty();
      var channel = workerChannel(server.port());
      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();

        assertThat(sessions.verifiedVideoCodecFamiliesByWorker(UUID.randomUUID())).isEmpty();
      } finally {
        shutdown(channel);
      }

      await()
          .atMost(5, TimeUnit.SECONDS)
          .until(() -> !sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID));
      assertThat(sessions.encoders(SOURCE_NAMESPACE_ID, FREE_NOW).codecFamilies()).isEmpty();
      assertThat(sessions.verifiedVideoCodecFamiliesByWorker(SOURCE_NAMESPACE_ID)).isEmpty();
    }
  }

  // A connected worker without a verified encoder is faulty, which lets a stream session copy over
  // the viewer's limits (ADR 0050), so its answer must differ from no connected worker at all.
  @Test
  @DisplayName(
      "Should list the connected worker with no verified encoder families when it has no verified"
          + " encoder")
  void shouldListTheConnectedWorkerWithNoVerifiedEncoderFamiliesWhenItHasNoVerifiedEncoder()
      throws Exception {
    var withoutEncoders =
        WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID)).build();
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try (var worker =
          connect(
              sessions,
              channel,
              registration(
                  workerIdentity(AUTHENTICATED_WORKER_ID, UUID.randomUUID()), withoutEncoders))) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();

        assertThat(sessions.verifiedVideoCodecFamiliesByWorker(SOURCE_NAMESPACE_ID))
            .containsExactly(new WorkerVerifiedCodecFamilies(AUTHENTICATED_WORKER_ID, Set.of()));
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should report each source-accessible worker's verified codec families when workers connect")
  void shouldReportEachSourceAccessibleWorkersVerifiedCodecFamiliesWhenWorkersConnect()
      throws Exception {
    var av1WorkerId = UUID.randomUUID();
    var av1Capabilities =
        WorkerCapabilities.newBuilder()
            .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
            .addVideoEncoders(softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"))
            .build();
    try (var sessions = sessions()) {
      sessions.start();
      var h264Channel = workerChannel(server.port());
      var av1Channel = plaintextChannelBuilder(server.port(), av1WorkerId).build();
      try (var h264Worker = connect(sessions, h264Channel, AUTHENTICATED_WORKER_ID);
          var av1Worker =
              connect(
                  sessions,
                  av1Channel,
                  registration(workerIdentity(av1WorkerId, UUID.randomUUID()), av1Capabilities))) {
        assertThat(h264Worker.nextResponse().hasSessionAccepted()).isTrue();
        assertThat(av1Worker.nextResponse().hasSessionAccepted()).isTrue();
        var executor =
            new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
        var otherSource =
            new RemoteTranscodeExecutor(sessions, UUID.randomUUID(), Path.of("/media"));

        assertThat(executor.verifiedVideoCodecFamiliesByWorker())
            .containsExactlyInAnyOrder(
                new WorkerVerifiedCodecFamilies(AUTHENTICATED_WORKER_ID, Set.of("h264")),
                new WorkerVerifiedCodecFamilies(av1WorkerId, Set.of("av1")));
        assertThat(otherSource.verifiedVideoCodecFamiliesByWorker()).isEmpty();
      } finally {
        shutdown(h264Channel);
        shutdown(av1Channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should bound active variant ownership by advertised worker capacity when handling a worker session")
  void shouldBoundActiveVariantOwnershipByAdvertisedWorkerCapacityWhenHandlingWorkerSession()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
        var first = variantJob();
        var second = registered(variantJob());
        assertThat(sessions.dispatch(registered(first), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(first);
        assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();

        assertThatThrownBy(() -> sessions.dispatch(second, Optional.empty()))
            .isInstanceOf(TranscodeException.class);

        worker.send(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptCompleted(
                    JobAttemptCompleted.newBuilder().setJobAttemptId(first.getJobAttemptId()))
                .build());
        await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> sessions.availableSlots(SOURCE_NAMESPACE_ID) == 1);
        assertThat(sessions.dispatch(second, Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(second.job());
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject worker operations outside connection-owned variant state when handling a worker session")
  void shouldRejectWorkerOperationsOutsideConnectionOwnedVariantStateWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        assertThat(sessions.stopVariant(reg(UUID.randomUUID()), "720p", UUID.randomUUID()))
            .isFalse();
        assertThat(
                sessions.dispatch(
                    registered(variantJob().toBuilder().clearSource().build()), Optional.empty()))
            .isEmpty();
        assertThat(sessions.isRunning(reg(UUID.randomUUID()), "720p")).isFalse();

        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        assertThat(sessions.isRunning(reg(fromProto(job.getStreamSessionId())), "missing"))
            .isFalse();
        var metadata =
            segmentMetadata(workerSession, identity, job).setContentLengthBytes(1).build();
        var unownedMetadata =
            List.of(
                metadata.toBuilder().setWorkerSessionId(toProto(UUID.randomUUID())).build(),
                metadata.toBuilder().setWorker(workerIdentity(UUID.randomUUID())).build(),
                metadata.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build(),
                metadata.toBuilder().setStreamSessionId(toProto(UUID.randomUUID())).build(),
                metadata.toBuilder().setJobId(toProto(UUID.randomUUID())).build(),
                metadata.toBuilder().setVariantLabel("other").build());

        unownedMetadata.forEach(unowned ->
            assertUploadRejected(
                upload(channel, unowned, new byte[] {1}), Status.Code.PERMISSION_DENIED));
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject a segment uploaded by a replaced worker connection when handling a worker session")
  void shouldRejectSegmentUploadedByReplacedWorkerConnectionWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var firstIdentity = workerIdentity(UUID.randomUUID());
        var first = connect(sessions, channel, firstIdentity);
        var firstSession = first.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(first.nextResponse().getStartVariant().getJob()).isEqualTo(job);

        var replacement = connect(sessions, channel, workerIdentity(UUID.randomUUID()));
        assertThat(replacement.nextResponse().hasSessionAccepted()).isTrue();
        assertUploadRejected(first::awaitClosed, Status.Code.ABORTED);
        var segmentData = "stale segment".getBytes();
        var metadata =
            segmentMetadata(firstSession, firstIdentity, job)
                .setContentLengthBytes(segmentData.length)
                .build();

        assertUploadRejected(upload(channel, metadata, segmentData), Status.Code.PERMISSION_DENIED);
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
        replacement.close();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should end the replacement attempt and keep the stored segments when its initialization segment differs")
  void shouldEndReplacementAttemptAndKeepStoredSegmentsWhenItsInitializationSegmentDiffers(
      @TempDir Path segments) throws Exception {
    var segmentStore = new LocalSegmentStore(segments);
    var meterRegistry = new SimpleMeterRegistry();
    var storedInitialization = "ftyp moov from encoder A".getBytes();
    var firstMediaSegment = "moof mdat of segment 0".getBytes();
    var differingInitialization = "ftyp moov from encoder B".getBytes();
    try (var sessions = sessions(segmentStore, meterRegistry)) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var initial = variantJob();
        var streamSessionId = fromProto(initial.getStreamSessionId());
        segmentStore.acceptSegmentsOf(registered(initial).registration());
        assertThat(sessions.dispatch(registered(initial), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(initial);
        var initialUpload = segmentMetadata(workerSession, identity, initial);
        upload(
                channel,
                namedUploadMetadata(initialUpload, "init.mp4", storedInitialization),
                storedInitialization)
            .get(5, TimeUnit.SECONDS);
        upload(
                channel,
                namedUploadMetadata(initialUpload, "segment0.m4s", firstMediaSegment),
                firstMediaSegment)
            .get(5, TimeUnit.SECONDS);
        worker.send(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptFailed(
                    JobAttemptFailed.newBuilder()
                        .setJobAttemptId(initial.getJobAttemptId())
                        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED))
                .build());
        await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> !sessions.isRunning(reg(streamSessionId), "720p"));
        var replacement = initial.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
        assertThat(sessions.dispatch(registered(replacement), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(replacement);

        var refused =
            upload(
                channel,
                namedUploadMetadata(
                    segmentMetadata(workerSession, identity, replacement),
                    "init.mp4",
                    differingInitialization),
                differingInitialization);

        assertUploadRejected(refused, Status.Code.FAILED_PRECONDITION);
        assertThat(worker.nextResponse().getStopVariant().getJobAttemptId())
            .isEqualTo(replacement.getJobAttemptId());
        assertThat(sessions.isRunning(reg(streamSessionId), "720p")).isFalse();
        assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(1);
        assertThat(InitializationSegmentMismatchMetric.count(meterRegistry)).isEqualTo(1);
        var laterMediaSegment = "moof mdat of segment 1".getBytes();
        assertUploadRejected(
            upload(
                channel,
                namedUploadMetadata(
                    segmentMetadata(workerSession, identity, replacement),
                    "segment1.m4s",
                    laterMediaSegment),
                laterMediaSegment),
            Status.Code.PERMISSION_DENIED);
        assertThat(StoredSegments.bytes(segmentStore, streamSessionId, "720p/init.mp4"))
            .isEqualTo(storedInitialization);
        assertThat(StoredSegments.bytes(segmentStore, streamSessionId, "720p/segment0.m4s"))
            .isEqualTo(firstMediaSegment);
        assertThat(segmentStore.segmentExists(reg(streamSessionId), "720p/segment1.m4s")).isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName("Should not publish an incomplete segment upload when handling a worker session")
  void shouldNotPublishIncompleteSegmentUploadWhenHandlingWorkerSession() throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var identity = workerIdentity(UUID.randomUUID());
        var worker = connect(sessions, channel, identity);
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var segmentData = "partial segment".getBytes();
        var metadata =
            segmentMetadata(workerSession, identity, job)
                .setContentLengthBytes(segmentData.length + 1L)
                .build();

        assertUploadRejected(upload(channel, metadata, segmentData), Status.Code.INVALID_ARGUMENT);
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
        worker.close();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject malformed segment uploads without publishing bytes when handling a worker session")
  void shouldRejectMalformedSegmentUploadsWithoutPublishingBytesWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var metadata =
            segmentMetadata(workerSession, identity, job).setContentLengthBytes(1).build();

        assertUploadRejected(uploadRequests(channel, List.of()), Status.Code.INVALID_ARGUMENT);
        assertUploadRejected(
            uploadRequests(
                channel,
                List.of(
                    UploadSegmentRequest.newBuilder()
                        .setData(ByteString.copyFromUtf8("x"))
                        .build())),
            Status.Code.INVALID_ARGUMENT);
        assertUploadRejected(
            uploadRequests(channel, List.of(UploadSegmentRequest.getDefaultInstance())),
            Status.Code.INVALID_ARGUMENT);
        assertUploadRejected(
            uploadRequests(
                channel,
                List.of(
                    UploadSegmentRequest.newBuilder()
                        .setMetadata(
                            metadata.toBuilder().setContentLengthBytes(128L * 1024 * 1024 + 1))
                        .build())),
            Status.Code.INVALID_ARGUMENT);
        assertUploadRejected(
            uploadRequests(
                channel,
                List.of(
                    UploadSegmentRequest.newBuilder()
                        .setMetadata(
                            metadata.toBuilder()
                                .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4))
                        .build())),
            Status.Code.INVALID_ARGUMENT);
        assertUploadRejected(
            uploadRequests(
                channel,
                List.of(
                    UploadSegmentRequest.newBuilder().setMetadata(metadata).build(),
                    UploadSegmentRequest.newBuilder().setMetadata(metadata).build())),
            Status.Code.INVALID_ARGUMENT);
        assertUploadRejected(
            uploadRequests(
                channel,
                List.of(
                    UploadSegmentRequest.newBuilder().setMetadata(metadata).build(),
                    UploadSegmentRequest.newBuilder()
                        .setData(ByteString.copyFromUtf8("too long"))
                        .build())),
            Status.Code.INVALID_ARGUMENT);
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject an oversized segment upload frame at the transport boundary when handling a worker session")
  void shouldRejectOversizedSegmentUploadFrameAtTransportBoundaryWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var segmentData = new byte[128 * 1024];
        var metadata =
            segmentMetadata(workerSession, identity, job)
                .setContentLengthBytes(segmentData.length)
                .build();

        assertUploadRejected(
            upload(channel, metadata, segmentData), Status.Code.RESOURCE_EXHAUSTED);
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();

        var validSegment = "complete segment".getBytes();
        var accepted =
            upload(
                    channel,
                    metadata.toBuilder().setContentLengthBytes(validSegment.length).build(),
                    validSegment)
                .get(5, TimeUnit.SECONDS);
        assertThat(accepted.getAcceptedLengthBytes()).isEqualTo(validSegment.length);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should mark the refused upload across the transport when a worker opens one upload more than its segment upload limit")
  void shouldMarkTheRefusedUploadAcrossTheTransportWhenWorkerOpensOneUploadMoreThanItsLimit()
      throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());
      try (var worker = connect(sessions, channel, workerIdentity(UUID.randomUUID()))) {
        var limit = worker.nextResponse().getSessionAccepted().getSegmentUploadLimit();
        var uploads =
            IntStream.rangeClosed(0, limit).mapToObj(_ -> beginSegmentUpload(channel)).toList();

        var firstEnded =
            CompletableFuture.anyOf(
                uploads.stream()
                    .map(SegmentUploadAttempt::response)
                    .toArray(CompletableFuture[]::new));

        assertThatThrownBy(() -> firstEnded.get(5, TimeUnit.SECONDS))
            .rootCause()
            .satisfies(refusal -> {
              assertThat(Status.fromThrowable(refusal).getCode())
                  .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
              assertThat(statusDetails(refusal))
                  .singleElement()
                  .matches(detail -> detail.is(SegmentUploadLimitReached.class));
            });
        uploads.forEach(upload -> upload.requests().onError(Status.CANCELLED.asRuntimeException()));
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject unsafe segment metadata without publishing bytes when handling a worker session")
  void shouldRejectUnsafeSegmentMetadataWithoutPublishingBytesWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var metadata =
            segmentMetadata(workerSession, identity, job).setContentLengthBytes(1).build();
        var invalidMetadata =
            List.of(
                metadata.toBuilder().setContentLengthBytes(0).build(),
                metadata.toBuilder().setContentLengthBytes(-1).build(),
                metadata.toBuilder().setContentLengthBytes(128L * 1024 * 1024 + 1).build(),
                metadata.toBuilder().setSegmentName(" ").build(),
                metadata.toBuilder().setSegmentName("../segment0.m4s").build(),
                metadata.toBuilder().setSegmentName("nested/segment0.m4s").build(),
                metadata.toBuilder().setSegmentName("nested\\segment0.m4s").build(),
                metadata.toBuilder()
                    .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_UNSPECIFIED)
                    .build(),
                metadata.toBuilder()
                    .setSegmentName("segment0.ts")
                    .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP2T)
                    .build(),
                metadata.toBuilder().setContentTypeValue(999).build(),
                metadata.toBuilder().clearContent().build());

        invalidMetadata.forEach(unsafe ->
            assertUploadRejectedAsInvalidMetadata(upload(channel, unsafe, new byte[] {1})));
        assertThat(
                sessions.stopVariant(
                    reg(fromProto(job.getStreamSessionId())),
                    job.getVariant().getVariantLabel(),
                    fromProto(job.getJobAttemptId())))
            .isTrue();
        assertThat(worker.nextResponse().hasStopVariant()).isTrue();

        for (var unsafeName : List.of(" ", "..", "720/p", "720\\p")) {
          var unsafeJob =
              variantJob().toBuilder()
                  .setVariant(VariantSpec.newBuilder().setVariantLabel(unsafeName))
                  .build();
          assertThat(sessions.dispatch(registered(unsafeJob), Optional.empty())).isPresent();
          assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(unsafeJob);
          var unsafe =
              segmentMetadata(workerSession, identity, unsafeJob).setContentLengthBytes(1).build();

          assertUploadRejectedAsInvalidMetadata(upload(channel, unsafe, new byte[] {1}));
          assertThat(
                  sessions.stopVariant(
                      reg(fromProto(unsafeJob.getStreamSessionId())),
                      unsafeJob.getVariant().getVariantLabel(),
                      fromProto(unsafeJob.getJobAttemptId())))
              .isTrue();
          assertThat(worker.nextResponse().hasStopVariant()).isTrue();
        }
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.ts"))
            .isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should report storage failure without accepting a segment when handling a worker session")
  void shouldReportStorageFailureWithoutAcceptingSegmentWhenHandlingWorkerSession()
      throws Exception {
    try (var sessions = sessions(new FailingSegmentStore())) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var data = "segment".getBytes();
        var metadata =
            segmentMetadata(workerSession, identity, job)
                .setContentLengthBytes(data.length)
                .build();

        assertUploadRejected(upload(channel, metadata, data), Status.Code.INTERNAL);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject an upload that loses connection ownership before publication when handling a worker session")
  void shouldRejectUploadThatLosesConnectionOwnershipBeforePublicationWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var identity = workerIdentity(UUID.randomUUID());
        var worker = connect(sessions, channel, identity);
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var segmentData = ByteString.copyFromUtf8("in flight");
        var upload = beginSegmentUpload(channel);
        upload
            .requests()
            .onNext(
                UploadSegmentRequest.newBuilder()
                    .setMetadata(
                        segmentMetadata(workerSession, identity, job)
                            .setContentLengthBytes(segmentData.size()))
                    .build());
        upload.requests().onNext(UploadSegmentRequest.newBuilder().setData(segmentData).build());

        var replacement = connect(sessions, channel, workerIdentity(UUID.randomUUID()));
        assertThat(replacement.nextResponse().hasSessionAccepted()).isTrue();
        assertUploadRejected(worker::awaitClosed, Status.Code.ABORTED);
        upload.requests().onCompleted();

        assertUploadRejected(upload.response(), Status.Code.PERMISSION_DENIED);
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
        replacement.close();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject an upload that loses ownership during publication when handling a worker session")
  void shouldRejectUploadThatLosesOwnershipDuringPublicationWhenHandlingWorkerSession()
      throws Exception {
    var segmentStore = new BlockingSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());
      var identity = workerIdentity(UUID.randomUUID());

      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
        var data = "segment".getBytes();
        var metadata =
            segmentMetadata(workerSession, identity, job)
                .setContentLengthBytes(data.length)
                .build();
        var upload = upload(channel, metadata, data);
        assertThat(segmentStore.awaitPreparation(Duration.ofSeconds(5))).isTrue();

        assertThat(
                sessions.stopVariant(
                    reg(fromProto(job.getStreamSessionId())),
                    job.getVariant().getVariantLabel(),
                    fromProto(job.getJobAttemptId())))
            .isTrue();
        assertThat(worker.nextResponse().hasStopVariant()).isTrue();
        segmentStore.continuePreparation();

        assertUploadRejected(upload, Status.Code.PERMISSION_DENIED);
        assertThat(
                segmentStore.segmentExists(
                    reg(fromProto(job.getStreamSessionId())), "720p/segment0.m4s"))
            .isFalse();
      } finally {
        segmentStore.continuePreparation();
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should expose live worker connections as execution targets for their namespace when handling a worker session")
  void
      shouldExposeLiveWorkerConnectionsAsExecutionTargetsForTheirNamespaceWhenHandlingWorkerSession()
          throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      assertThat(
              sessions.eligibleWorkers(SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
          .isEmpty();
      var channel = workerChannel(server.port());

      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var expectedTarget =
            ExecutionTargetId.forWorkerSession(fromProto(workerSession.getWorkerSessionId()));

        assertThat(
                sessions.eligibleWorkers(
                    SOURCE_NAMESPACE_ID, streamCopyDecision(), Optional.empty()))
            .containsExactly(expectedTarget);
        assertThat(
                sessions.eligibleWorkers(UUID.randomUUID(), streamCopyDecision(), Optional.empty()))
            .isEmpty();

        var job = variantJob();
        assertThat(
                sessions.dispatchTo(
                    new ExecutionTargetId(UUID.randomUUID().toString()),
                    registered(job),
                    Optional.empty()))
            .isEqualTo(new JobDispatch.Refused(StartRefusal.INCOMPATIBLE));
        assertThat(sessions.dispatchTo(expectedTarget, registered(job), Optional.empty()))
            .isInstanceOf(JobDispatch.Dispatched.class);
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should dispatch jobs carrying the handle's attempt identity end to end when handling a worker session")
  void shouldDispatchJobsCarryingTheHandlesAttemptIdentityEndToEndWhenHandlingWorkerSession()
      throws Exception {
    var request =
        TranscodeRequest.builder()
            .registration(reg(UUID.randomUUID()))
            .sourcePath(Path.of("/media/movie.mkv"))
            .targetSegmentDuration(6)
            .transcodeDecision(StreamSessionFixture.remuxDecision())
            .width(1920)
            .height(1080)
            .bitrate(5_000_000)
            .variantLabel("720p")
            .encoderPreset(Optional.of(EncoderPreset.FASTER))
            .build();

    var dispatched = dispatchThroughRemoteExecutor(request);

    // The attempt identity is minted once, upstream: the dispatched job, the returned handle,
    // and any later failure result all name the same attempt.
    var handle = dispatched.handle();
    assertThat(fromProto(dispatched.job().getJobAttemptId())).isEqualTo(handle.attemptId());
    assertThat(handle.attemptId()).isEqualTo(request.attemptId());
  }

  @Test
  @DisplayName(
      "Should reject stale uploads after a reported failure when handling a worker session")
  void shouldRejectStaleUploadsAfterReportedFailureWhenHandlingWorkerSession() throws Exception {
    var segmentStore = new FakeSegmentStore();
    try (var sessions = sessions(segmentStore)) {
      sessions.start();
      var channel = workerChannel(server.port());

      var identity = workerIdentity(UUID.randomUUID());
      try (var worker = connect(sessions, channel, identity)) {
        var workerSession = worker.nextResponse().getSessionAccepted();
        var job = variantJob();
        var streamSessionId = fromProto(job.getStreamSessionId());
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);

        worker.send(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptFailed(
                    JobAttemptFailed.newBuilder()
                        .setJobAttemptId(job.getJobAttemptId())
                        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED))
                .build());
        await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> !sessions.isRunning(reg(streamSessionId), "720p"));

        // The failed attempt no longer authorizes uploads: its data plane is fenced too.
        var stale = "stale".getBytes();
        var metadata =
            segmentMetadata(workerSession, identity, job)
                .setContentLengthBytes(stale.length)
                .build();
        assertUploadRejected(upload(channel, metadata, stale), Status.Code.PERMISSION_DENIED);
        assertThat(segmentStore.segmentExists(reg(streamSessionId), "720p/segment0.m4s")).isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName(
      "Should release attempts on completion and tolerate planned-stop confirmations when handling a worker session")
  void
      shouldReleaseAttemptsOnCompletionAndToleratePlannedStopConfirmationsWhenHandlingWorkerSession()
          throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try (var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID)) {
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var stoppedJob = variantJob();
        var stoppedSession = fromProto(stoppedJob.getStreamSessionId());
        assertThat(sessions.dispatch(registered(stoppedJob), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(stoppedJob);
        assertThat(
                sessions.stopVariant(
                    reg(stoppedSession), "720p", fromProto(stoppedJob.getJobAttemptId())))
            .isTrue();
        assertThat(worker.nextResponse().getStopVariant().getJobAttemptId())
            .isEqualTo(stoppedJob.getJobAttemptId());
        worker.send(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptStopped(
                    JobAttemptStopped.newBuilder().setJobAttemptId(stoppedJob.getJobAttemptId()))
                .build());

        // The server reads the completion after the late stop confirmation on the same stream.
        var completedJob = variantJob();
        var completedSession = fromProto(completedJob.getStreamSessionId());
        assertThat(sessions.dispatch(registered(completedJob), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(completedJob);
        worker.send(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptCompleted(
                    JobAttemptCompleted.newBuilder()
                        .setJobAttemptId(completedJob.getJobAttemptId()))
                .build());
        await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> !sessions.isRunning(reg(completedSession), "720p"));

        var laterJob = variantJob();
        assertThat(sessions.dispatch(registered(laterJob), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(laterJob);
        assertThat(sessions.isRunning(reg(stoppedSession), "720p")).isFalse();
      } finally {
        shutdown(channel);
      }
    }
  }

  @Test
  @DisplayName("Should release jobs abandoned by a closing worker when handling a worker session")
  void shouldReleaseJobsAbandonedByClosingWorkerWhenHandlingWorkerSession() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var channel = workerChannel(server.port());

      try {
        var worker = connect(sessions, channel, AUTHENTICATED_WORKER_ID);
        assertThat(worker.nextResponse().hasSessionAccepted()).isTrue();
        var job = variantJob();
        var streamSessionId = fromProto(job.getStreamSessionId());
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(worker.nextResponse().getStartVariant().getJob()).isEqualTo(job);

        worker.close();

        await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> !sessions.isRunning(reg(streamSessionId), "720p"));
      } finally {
        shutdown(channel);
      }
    }
  }

  private WorkerSessions sessions() {
    return sessions(new FakeSegmentStore());
  }

  private WorkerSessions sessions(SegmentStore segmentStore) {
    return sessions(segmentStore, new SimpleMeterRegistry());
  }

  private WorkerSessions sessions(SegmentStore segmentStore, MeterRegistry meterRegistry) {
    return WorkerSessions.builder()
        .stillRegistered(_ -> true)
        .eventPublisher(new CapturingEventPublisher())
        .configuration(CONFIGURATION)
        .listener(server)
        .segmentStore(segmentStore)
        .meterRegistry(meterRegistry)
        .build();
  }

  private ManagedChannel workerChannel(int port) {
    return plaintextChannelBuilder(port, AUTHENTICATED_WORKER_ID).build();
  }

  private ManagedChannel unauthenticatedChannel(int port) {
    return NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
  }

  private CompletableFuture<EstablishWorkerSessionResponse> register(
      ManagedChannel channel, UUID reportedWorkerId) {
    return send(channel, registration(reportedWorkerId));
  }

  private CompletableFuture<EstablishWorkerSessionResponse> send(
      ManagedChannel channel, EstablishWorkerSessionRequest request) {
    var response = new CompletableFuture<EstablishWorkerSessionResponse>();
    var requestObserver =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .establishWorkerSession(new FirstResponseObserver(response));
    requestObserver.onNext(request);
    return response;
  }

  private TestWorkerConnection connect(
      WorkerSessions sessions, ManagedChannel channel, UUID workerId) {
    return connect(sessions, channel, workerIdentity(workerId, UUID.randomUUID()));
  }

  private TestWorkerConnection connect(
      WorkerSessions sessions, ManagedChannel channel, WorkerIdentity worker) {
    return connect(sessions, channel, registration(worker));
  }

  private TestWorkerConnection connect(
      WorkerSessions sessions, ManagedChannel channel, EstablishWorkerSessionRequest registration) {
    var responses = new LinkedBlockingQueue<EstablishWorkerSessionResponse>();
    var closed = new CompletableFuture<Void>();
    var requestObserver =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .establishWorkerSession(new QueuedResponseObserver(responses, closed));
    requestObserver.onNext(registration);
    return new TestWorkerConnection(
        requestObserver, responses, closed, sessions, registration.getRegistration());
  }

  private VariantJob variantJob() {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .build();
  }

  private EstablishWorkerSessionRequest registration(UUID workerId) {
    return registration(workerIdentity(workerId, UUID.randomUUID()));
  }

  private EstablishWorkerSessionRequest registration(WorkerIdentity worker) {
    return registration(worker, SOURCE_NAMESPACE_ID);
  }

  private EstablishWorkerSessionRequest registration(
      WorkerIdentity worker, UUID sourceNamespaceId) {
    return registration(worker, capabilities(sourceNamespaceId));
  }

  private EstablishWorkerSessionRequest registration(
      WorkerIdentity worker, WorkerCapabilities capabilities) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setRegistration(
            WorkerRegistration.newBuilder()
                .setWorker(worker)
                .setCapabilities(capabilities)
                .setAvailableSlots(1))
        .build();
  }

  private static WorkerCapabilities capabilities(UUID sourceNamespaceId) {
    return WorkerCapabilities.newBuilder()
        .addSourceNamespaceIds(toProto(sourceNamespaceId))
        .addVideoEncoders(softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264"))
        .build();
  }

  private WorkerIdentity workerIdentity(UUID bootId) {
    return workerIdentity(AUTHENTICATED_WORKER_ID, bootId);
  }

  private WorkerIdentity workerIdentity(UUID workerId, UUID bootId) {
    return WorkerIdentity.newBuilder()
        .setWorkerId(toProto(workerId))
        .setBootId(toProto(bootId))
        .build();
  }

  private SegmentUploadMetadata.Builder segmentMetadata(
      WorkerSessionAccepted workerSession, WorkerIdentity worker, VariantJob job) {
    return SegmentUploadMetadata.newBuilder()
        .setWorkerSessionId(workerSession.getWorkerSessionId())
        .setWorker(worker)
        .setStreamSessionId(job.getStreamSessionId())
        .setJobId(job.getJobId())
        .setJobAttemptId(job.getJobAttemptId())
        .setVariantLabel(job.getVariant().getVariantLabel())
        .setSegmentName("segment0.m4s")
        .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
  }

  private static SegmentUploadMetadata namedUploadMetadata(
      SegmentUploadMetadata.Builder metadata, String segmentName, byte[] data) {
    return metadata.setSegmentName(segmentName).setContentLengthBytes(data.length).build();
  }

  private CompletableFuture<UploadSegmentResponse> upload(
      ManagedChannel channel, SegmentUploadMetadata metadata, byte[] data) {
    return uploadRequests(
        channel,
        List.of(
            UploadSegmentRequest.newBuilder().setMetadata(metadata).build(),
            UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(data)).build()));
  }

  private CompletableFuture<UploadSegmentResponse> uploadRequests(
      ManagedChannel channel, List<UploadSegmentRequest> requests) {
    var upload = beginSegmentUpload(channel);
    requests.forEach(upload.requests()::onNext);
    upload.requests().onCompleted();
    return upload.response();
  }

  private SegmentUploadAttempt beginSegmentUpload(ManagedChannel channel) {
    var response = new CompletableFuture<UploadSegmentResponse>();
    var requests =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .uploadSegment(new UploadResponseObserver(response));
    return new SegmentUploadAttempt(requests, response);
  }

  private void assertUploadRejected(CompletableFuture<?> response, Status.Code expectedStatus) {
    assertUploadRejected(() -> response.get(5, TimeUnit.SECONDS), expectedStatus);
  }

  private void assertUploadRejected(ThrowingCallable operation, Status.Code expectedStatus) {
    assertThatThrownBy(operation)
        .rootCause()
        .matches(throwable -> Status.fromThrowable(throwable).getCode() == expectedStatus);
  }

  private void assertUploadRejectedAsInvalidMetadata(
      CompletableFuture<UploadSegmentResponse> response) {
    assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
        .rootCause()
        .matches(throwable -> {
          var status = Status.fromThrowable(throwable);
          return status.getCode() == Status.Code.INVALID_ARGUMENT
              && status.getDescription().equals("Segment metadata is invalid");
        });
  }

  private void shutdown(ManagedChannel channel) throws InterruptedException {
    channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
  }

  private record FirstResponseObserver(CompletableFuture<EstablishWorkerSessionResponse> response)
      implements StreamObserver<EstablishWorkerSessionResponse> {

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      response.complete(value);
    }

    @Override
    public void onError(Throwable throwable) {
      response.completeExceptionally(throwable);
    }

    @Override
    public void onCompleted() {
      if (!response.isDone()) {
        response.completeExceptionally(new IllegalStateException("Worker session closed"));
      }
    }
  }

  private record QueuedResponseObserver(
      BlockingQueue<EstablishWorkerSessionResponse> responses, CompletableFuture<Void> closed)
      implements StreamObserver<EstablishWorkerSessionResponse> {

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      responses.add(value);
    }

    @Override
    public void onError(Throwable throwable) {
      closed.completeExceptionally(throwable);
    }

    @Override
    public void onCompleted() {
      closed.complete(null);
    }
  }

  private record UploadResponseObserver(CompletableFuture<UploadSegmentResponse> response)
      implements StreamObserver<UploadSegmentResponse> {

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
      if (!response.isDone()) {
        response.completeExceptionally(new IllegalStateException("Segment upload closed"));
      }
    }
  }

  private record SegmentUploadAttempt(
      StreamObserver<UploadSegmentRequest> requests,
      CompletableFuture<UploadSegmentResponse> response) {}

  private static final class FailingSegmentStore extends FakeSegmentStore {

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      throw new IllegalStateException("Storage unavailable");
    }
  }

  // Reading the acceptance waits until the sessions expose the worker in its first namespace.
  private record TestWorkerConnection(
      StreamObserver<EstablishWorkerSessionRequest> requests,
      BlockingQueue<EstablishWorkerSessionResponse> responses,
      CompletableFuture<Void> closed,
      WorkerSessions sessions,
      WorkerRegistration registration)
      implements AutoCloseable {

    private EstablishWorkerSessionResponse nextResponse() throws InterruptedException {
      var response = responses.poll(5, TimeUnit.SECONDS);
      assertThat(response).as("worker session response must arrive").isNotNull();
      if (response.hasSessionAccepted()) {
        awaitExposedWorker(
            sessions,
            fromProto(registration.getCapabilities().getSourceNamespaceIds(0)),
            fromProto(registration.getWorker().getWorkerId()));
      }

      return response;
    }

    private void awaitClosed() throws Exception {
      closed.get(5, TimeUnit.SECONDS);
    }

    private void send(EstablishWorkerSessionRequest request) {
      requests.onNext(request);
    }

    @Override
    public void close() {
      requests.onCompleted();
    }
  }
}
