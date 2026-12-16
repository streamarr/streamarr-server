package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.awaitExposedWorker;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.transcode.v1.BackgroundProbeCapacityControl;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.ReportProbeAttemptResponse;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * A gRPC worker session driven by the test: it records server commands, and sends each probe report
 * in a report call of its own.
 */
public final class LoopbackProbeWorker implements AutoCloseable {

  private final ManagedChannel channel;
  private final StreamObserver<EstablishWorkerSessionRequest> requests;
  private final BlockingQueue<EstablishWorkerSessionResponse> responses =
      new LinkedBlockingQueue<>();
  private final CompletableFuture<Status> terminated = new CompletableFuture<>();
  private final WorkerSessionAccepted accepted;
  private final WorkerIdentity identity;
  private final WorkerProbeReporter reporter;
  private final List<CompletableFuture<?>> reportCalls = new CopyOnWriteArrayList<>();
  private volatile boolean sessionEnded;

  /**
   * Registers a session advertising the probe version, slots and capacities, as {@code WORKER_ID}
   * unless named otherwise, and returns once the sessions expose it. Unset: playback probe capacity
   * 2, packet scan capacity 1, and no measurement or subtitle extraction version.
   */
  @Builder
  @SuppressWarnings("java:S107") // The builder names each argument at the call site.
  private LoopbackProbeWorker(
      @NonNull WorkerSessions sessions,
      int port,
      int probeVersion,
      int availableSlots,
      int backgroundProbeCapacity,
      Integer playbackProbeCapacity,
      Integer keyframePacketScanCapacity,
      UUID workerId,
      @Singular List<Integer> measurementVersions,
      @Singular List<Integer> subtitleExtractionVersions,
      int subtitleExtractionCapacity)
      throws Exception {
    var worker = WORKER_ID;
    if (workerId != null) {
      worker = workerId;
    }

    var playbackProbes = 2;
    if (playbackProbeCapacity != null) {
      playbackProbes = playbackProbeCapacity;
    }

    var keyframePacketScans = 1;
    if (keyframePacketScanCapacity != null) {
      keyframePacketScans = keyframePacketScanCapacity;
    }

    identity =
        WorkerIdentity.newBuilder()
            .setWorkerId(toProto(worker))
            .setBootId(toProto(UUID.randomUUID()))
            .build();
    channel = plaintextChannelBuilder(port, worker).build();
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
                    terminated.complete(Status.fromThrowable(throwable));
                  }

                  @Override
                  public void onCompleted() {
                    terminated.complete(Status.OK);
                  }
                });
    requests.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(
                WorkerRegistration.newBuilder()
                    .setAvailableSlots(availableSlots)
                    .setBackgroundProbeCapacity(backgroundProbeCapacity)
                    .setPlaybackProbeCapacity(playbackProbes)
                    .setKeyframePacketScanCapacity(keyframePacketScans)
                    .setBackgroundProbeCapacityControl(
                        BackgroundProbeCapacityControl.BACKGROUND_PROBE_CAPACITY_CONTROL_FIXED)
                    .setSubtitleExtractionCapacity(subtitleExtractionCapacity)
                    .setWorker(identity)
                    .setCapabilities(
                        WorkerCapabilities.newBuilder()
                            .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                            .addProbeVersions(probeVersion)
                            .addAllMeasurementVersions(measurementVersions)
                            .addAllSubtitleExtractionVersions(subtitleExtractionVersions)))
            .build());
    var first = nextResponse();
    assertThat(first.hasSessionAccepted()).isTrue();
    accepted = first.getSessionAccepted();
    awaitExposedWorker(sessions, SOURCE_NAMESPACE_ID, worker);
    reporter =
        WorkerProbeReporter.builder()
            .channel(channel)
            .workerSessionId(accepted.getWorkerSessionId())
            .worker(identity)
            .build();
  }

  /** The limits and the worker session id that the server stated when it accepted the session. */
  public WorkerSessionAccepted accepted() {
    return accepted;
  }

  public EstablishWorkerSessionResponse nextResponse() throws InterruptedException {
    return nextResponse(Duration.ofSeconds(5));
  }

  public EstablishWorkerSessionResponse nextResponse(Duration timeout) throws InterruptedException {
    var response = responses.poll(timeout.toNanos(), TimeUnit.NANOSECONDS);
    assertThat(response).isNotNull();
    return response;
  }

  /** Whether every command that the server sent so far was taken by {@link #nextResponse}. */
  public boolean hasNoResponse() {
    return responses.isEmpty();
  }

  public void changeProbeCapacities(int backgroundProbeCapacity, int keyframePacketScanCapacity) {
    requests.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setProbeCapacityChanged(
                ProbeCapacityChanged.newBuilder()
                    .setBackgroundProbeCapacity(backgroundProbeCapacity)
                    .setKeyframePacketScanCapacity(keyframePacketScanCapacity))
            .build());
  }

  /** Tells the server that the probe attempt has ended on the worker without a probe report. */
  public void endWithoutReport(Uuid probeAttemptId) {
    requests.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setProbeAttemptEndedWithoutReport(
                ProbeAttemptEndedWithoutReport.newBuilder().setProbeAttemptId(probeAttemptId))
            .build());
  }

  /** Tells the server that the subtitle extraction attempt has ended without a report. */
  public void endSubtitleExtractionWithoutReport(Uuid subtitleExtractionAttemptId) {
    requests.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setSubtitleExtractionAttemptEndedWithoutReport(
                SubtitleExtractionAttemptEndedWithoutReport.newBuilder()
                    .setSubtitleExtractionAttemptId(subtitleExtractionAttemptId))
            .build());
  }

  /** Sends a probe report that holds the result alone, in a report call of its own. */
  public CompletableFuture<ReportProbeAttemptResponse> report(ProbeAttemptResult result) {
    return tracked(reporter.report(result));
  }

  /**
   * Sends the probe report in a report call of its own, in messages of at most 64 KiB of the
   * report. The future completes with the server's answer, or exceptionally with the status that
   * ended the report call.
   */
  public CompletableFuture<ReportProbeAttemptResponse> report(ProbeAttemptReport report) {
    return tracked(reporter.report(report));
  }

  /** As {@link #report(ProbeAttemptReport)}, in messages of at most this many bytes of it. */
  public CompletableFuture<ReportProbeAttemptResponse> report(
      ProbeAttemptReport report, int largestMessageBytes) {
    return tracked(reporter.report(report, largestMessageBytes));
  }

  private CompletableFuture<ReportProbeAttemptResponse> tracked(
      CompletableFuture<ReportProbeAttemptResponse> answer) {
    reportCalls.add(answer);
    return answer;
  }

  /** The metadata that names the subtitle extraction attempt, this worker and its session. */
  public SubtitleExtractionAttemptReportMetadata subtitleReportMetadata(
      Uuid subtitleExtractionAttemptId) {
    return SubtitleExtractionAttemptReportMetadata.newBuilder()
        .setWorkerSessionId(accepted.getWorkerSessionId())
        .setWorker(identity)
        .setSubtitleExtractionAttemptId(subtitleExtractionAttemptId)
        .build();
  }

  /** Opens the subtitle extraction attempt's report call, whose first request is its metadata. */
  public WorkerSubtitleReportCall reportSubtitleExtraction(Uuid subtitleExtractionAttemptId) {
    return reportSubtitleExtraction(subtitleReportMetadata(subtitleExtractionAttemptId));
  }

  /** Opens a subtitle extraction report call whose first request carries this metadata. */
  public WorkerSubtitleReportCall reportSubtitleExtraction(
      SubtitleExtractionAttemptReportMetadata metadata) {
    var call = WorkerSubtitleReportCall.open(channel, metadata);
    reportCalls.add(call.answer());
    return call;
  }

  /** Opens a subtitle extraction report call and sends no request yet. */
  public WorkerSubtitleReportCall openSubtitleReportCall() {
    var call = WorkerSubtitleReportCall.open(channel);
    reportCalls.add(call.answer());
    return call;
  }

  public CompletableFuture<Status> terminated() {
    return terminated;
  }

  public void disconnect() {
    channel.shutdownNow();
  }

  /** Ends the worker session and leaves its report calls open. */
  public void endSession() {
    sessionEnded = true;
    requests.onCompleted();
  }

  /**
   * Ends the worker session once the server has ended every report call, as a worker that shuts
   * down does. A report call is not ordered with the session, so ending the session first could end
   * a probe attempt before the server reads its report.
   */
  @Override
  public void close() throws InterruptedException {
    try {
      awaitReportCalls();
      if (!sessionEnded) {
        requests.onCompleted();
      }
    } finally {
      channel.shutdownNow();
      assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  private void awaitReportCalls() throws InterruptedException {
    var ended = new CountDownLatch(reportCalls.size());
    reportCalls.forEach(call -> call.whenComplete((_, _) -> ended.countDown()));
    assertThat(ended.await(5, TimeUnit.SECONDS)).as("The server ends every report call").isTrue();
  }
}
