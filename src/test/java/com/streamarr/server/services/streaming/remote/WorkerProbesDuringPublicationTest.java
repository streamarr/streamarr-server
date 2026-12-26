package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbePriority;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Worker Probes During Segment Publication Tests")
class WorkerProbesDuringPublicationTest {

  private static final int PROBE_VERSION = 1;
  // Well inside the five seconds for which the store holds a publication.
  private static final Duration BOUND = Duration.ofSeconds(2);
  private static final Duration PROBE_CANCELLATION_GRACE = Duration.ofSeconds(1);

  private static final WorkerSessionServerConfiguration CONFIGURATION =
      serverConfigurationBuilder().probeCancellationTimeout(PROBE_CANCELLATION_GRACE).build();

  private final PausingSegmentStore segmentStore = new PausingSegmentStore(new FakeSegmentStore());
  private final WorkerSessionServer server = new WorkerSessionServer(CONFIGURATION);

  @Test
  @DisplayName(
      "Should apply a probe capacity change and the cancel acknowledgement that follows it and keep"
          + " the worker when a segment publication is paused")
  void
      shouldApplyACapacityChangeAndTheCancelAcknowledgementAndKeepTheWorkerWhenPublicationIsPaused()
          throws Exception {
    try (var sessions = startedSessions();
        var worker = probeWorker(server, sessions);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = startVariant(sessions, worker);
      var request = probeRequest(ProbePriority.PROBE_PRIORITY_BACKGROUND);
      var probe = dispatched(sessions.dispatchProbe(request));
      assertThat(worker.nextResponse().getStartProbe().getRequest()).isEqualTo(request);

      try (var upload = pausedUpload(server, worker, start)) {
        assertThat(executor.submit(() -> probe.cancel(true))).succeedsWithin(BOUND).isEqualTo(true);
        assertThat(worker.nextResponse().getCancelProbe().getProbeAttemptId())
            .isEqualTo(request.getProbeAttemptId());

        worker.changeProbeCapacities(3, 1);
        worker.endWithoutReport(request.getProbeAttemptId());

        await()
            .during(PROBE_CANCELLATION_GRACE.plusMillis(250))
            .atMost(BOUND.plus(PROBE_CANCELLATION_GRACE))
            .until(() -> sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID));
        assertThat(worker.terminated()).isNotDone();
        await()
            .atMost(BOUND)
            .untilAsserted(() ->
                assertThat(sessions.probeCapacity(SOURCE_NAMESPACE_ID, PROBE_VERSION))
                    .extracting(
                        ProbeCapacity::backgroundProbeCapacity, ProbeCapacity::runningProbes)
                    .containsExactly(3, 0));
        assertThat(upload.answer()).isNotDone();
      }

      assertThat(sessions.isRunning(reg(fromProto(start.getJob().getStreamSessionId())), "720p"))
          .isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = ProbePriority.class,
      names = {"PROBE_PRIORITY_PLAYBACK", "PROBE_PRIORITY_BACKGROUND"})
  @DisplayName(
      "Should read the probe capacity and dispatch a probe without waiting when a segment"
          + " publication is paused")
  void shouldReadTheProbeCapacityAndDispatchAProbeWithoutWaitingWhenAPublicationIsPaused(
      ProbePriority priority) throws Exception {
    try (var sessions = startedSessions();
        var worker = probeWorker(server, sessions);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = startVariant(sessions, worker);
      var request = probeRequest(priority);

      try (var upload = pausedUpload(server, worker, start)) {
        assertThat(
                executor.submit(() -> sessions.probeCapacity(SOURCE_NAMESPACE_ID, PROBE_VERSION)))
            .succeedsWithin(BOUND)
            .extracting(ProbeCapacity::backgroundProbeCapacity)
            .isEqualTo(1);
        assertThat(executor.submit(() -> sessions.dispatchProbe(request)))
            .succeedsWithin(BOUND)
            .isInstanceOf(ProbeDispatch.Dispatched.class);
        assertThat(worker.nextResponse().getStartProbe().getRequest()).isEqualTo(request);
        assertThat(upload.answer()).isNotDone();
      }
    }
  }

  private WorkerSessions startedSessions() throws Exception {
    var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(CONFIGURATION)
            .listener(server)
            .segmentStore(segmentStore)
            .meterRegistry(new SimpleMeterRegistry())
            .build();
    sessions.start();
    return sessions;
  }

  private static LoopbackProbeWorker probeWorker(
      WorkerSessionServer server, WorkerSessions sessions) throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
        .port(server.port())
        .probeVersion(PROBE_VERSION)
        .availableSlots(1)
        .backgroundProbeCapacity(1)
        .build();
  }

  private static StartVariantCommand startVariant(
      WorkerSessions sessions, LoopbackProbeWorker worker) throws InterruptedException {
    var job =
        VariantJob.newBuilder()
            .setStreamSessionId(toProto(UUID.randomUUID()))
            .setJobId(toProto(UUID.randomUUID()))
            .setJobAttemptId(toProto(UUID.randomUUID()))
            .setSource(source())
            .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
            .build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var start = worker.nextResponse().getStartVariant();
    assertThat(start.getJob()).isEqualTo(job);
    return start;
  }

  /** Uploads the started job attempt's first media segment and waits until its publication. */
  private PausedUpload pausedUpload(
      WorkerSessionServer server, LoopbackProbeWorker worker, StartVariantCommand start)
      throws InterruptedException {
    segmentStore.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var job = start.getJob();
    var data = ByteString.copyFromUtf8("segment");
    var channel = plaintextChannelBuilder(server.port(), WORKER_ID).build();
    try {
      var answer = new CompletableFuture<UploadSegmentResponse>();
      var requests =
          TranscodeWorkerServiceGrpc.newStub(channel).uploadSegment(new AnswerObserver(answer));
      requests.onNext(
          UploadSegmentRequest.newBuilder()
              .setMetadata(
                  SegmentUploadMetadata.newBuilder()
                      .setWorkerSessionId(worker.accepted().getWorkerSessionId())
                      .setWorker(start.getTarget())
                      .setStreamSessionId(job.getStreamSessionId())
                      .setJobId(job.getJobId())
                      .setJobAttemptId(job.getJobAttemptId())
                      .setVariantLabel(job.getVariant().getVariantLabel())
                      .setSegmentName(SegmentNames.mediaSegmentName(0))
                      .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4)
                      .setContentLengthBytes(data.size()))
              .build());
      requests.onNext(UploadSegmentRequest.newBuilder().setData(data).build());
      requests.onCompleted();
      segmentStore.awaitPausedPublication();
      return new PausedUpload(segmentStore, channel, answer);
    } catch (InterruptedException | RuntimeException | AssertionError failure) {
      segmentStore.releasePublication();
      channel.shutdownNow();
      throw failure;
    }
  }

  private static ProbeRequest probeRequest(ProbePriority priority) {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(PROBE_VERSION)
        .setPriority(priority)
        .setSource(source())
        .build();
  }

  private static MediaSourceRef source() {
    return MediaSourceRef.newBuilder()
        .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
        .setRelativeKey("movie.mkv")
        .build();
  }

  /** Closing releases the publication, which then answers the upload. */
  private record PausedUpload(
      PausingSegmentStore store,
      ManagedChannel channel,
      CompletableFuture<UploadSegmentResponse> answer)
      implements AutoCloseable {

    @Override
    public void close() throws InterruptedException {
      try {
        store.releasePublication();
        assertThat(answer).succeedsWithin(BOUND);
      } finally {
        channel.shutdownNow();
        assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  private record AnswerObserver(CompletableFuture<UploadSegmentResponse> answer)
      implements StreamObserver<UploadSegmentResponse> {

    @Override
    public void onNext(UploadSegmentResponse value) {
      answer.complete(value);
    }

    @Override
    public void onError(Throwable throwable) {
      answer.completeExceptionally(throwable);
    }

    @Override
    public void onCompleted() {
      answer.completeExceptionally(
          new IllegalStateException("Segment upload closed without an answer"));
    }
  }
}
