package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.VariantJob;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import lombok.Builder;
import lombok.Locked;
import lombok.NonNull;
import org.springframework.context.ApplicationEventPublisher;

/**
 * The worker sessions of one server, and what the server asks of their workers. A listener serves
 * the sessions' gRPC service from start until close.
 */
final class WorkerSessions implements AutoCloseable {

  /** Serves the worker session gRPC service until it closes. */
  interface Listener {
    void serve(WorkerSessionGrpcService service) throws IOException;

    void close();
  }

  private final WorkerSessionServerConfiguration configuration;
  private final SegmentStore segmentStore;
  private final HeldSegmentRequests heldSegmentRequests;
  private final LiveWorkerConnectionRegistry connections;
  private final WorkerPlacement placement;
  private final PlaybackControl control;
  private final JobAttempts jobs;
  private final WorkerProbes probes;
  private final SubtitleExtractionAttempts subtitles;
  private final WorkerSessionGrpcService.Routes routes;
  private Listener listener;

  // Start and close take this monitor first. Named dispatch takes only the read lock
  // through the membership check, so one slow worker cannot hold up another. Fairness keeps
  // new dispatches behind a queued close.
  @SuppressWarnings("java:S1068") // Lombok's @Locked.Read and @Locked.Write use this field by name.
  private final ReadWriteLock lifecycle = new ReentrantReadWriteLock(true);

  // Read without this monitor by the commands that must not wait for a dispatch that waits on a
  // worker connection.
  private volatile boolean started;

  @Builder
  WorkerSessions(
      @NonNull WorkerSessionServerConfiguration configuration,
      @NonNull SegmentStore segmentStore,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.configuration = configuration;
    heldSegmentRequests = new HeldSegmentRequests(meterRegistry);
    var services =
        WorkerServices.builder()
            .configuration(configuration)
            .meterRegistry(meterRegistry)
            .heldRequests(heldSegmentRequests)
            .eventPublisher(eventPublisher)
            .build();
    connections = services.connections;
    placement = services.placement;
    control = services.control;
    jobs = services.jobs;
    probes = services.probes;
    subtitles = services.subtitles;
    routes = services.routes();
    this.segmentStore = segmentStore;
  }

  @Locked.Write("lifecycle")
  synchronized void start(@NonNull Listener listener) throws IOException {
    if (started) {
      throw new IllegalStateException("Worker session server is already started");
    }

    var service = new WorkerSessionGrpcService(routes, segmentStore);
    try {
      this.listener = listener;
      listener.serve(service);

      started = true;
    } finally {
      if (!started) {
        close();
      }
    }
  }

  HeldSegmentRequests heldSegmentRequests() {
    return heldSegmentRequests;
  }

  synchronized Optional<VariantDispatch> dispatch(
      VariantJob job, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.dispatch(job, pinnedEncoder);
  }

  synchronized ProbeDispatch dispatchProbe(ProbeRequest request) {
    requireStarted();
    return probes.dispatchProbe(request);
  }

  int measuredKeyframeIntervalLimit() {
    return configuration.probeReportLimits().measuredKeyframeIntervalLimit();
  }

  ProbeCapacity probeCapacity(UUID sourceNamespaceId, int probeVersion) {
    return probes.probeCapacity(sourceNamespaceId, probeVersion);
  }

  Optional<SubtitleExtractionAttempts.Running> startSubtitleExtraction(
      SubtitleExtractionRequest request, SubtitleReportTarget target) {
    requireStarted();
    return subtitles.start(request, target);
  }

  SubtitleExtractionCapacity subtitleExtractionCapacity(
      UUID sourceNamespaceId, int subtitleExtractionVersion) {
    return subtitles.capacity(sourceNamespaceId, subtitleExtractionVersion);
  }

  @Locked.Read("lifecycle")
  Optional<VariantDispatch> dispatchTo(
      ExecutionTargetId target,
      VariantJob job,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.dispatchTo(target, job, pinnedEncoder);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  synchronized Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.eligibleWorkers(sourceNamespaceId, decision, pinnedEncoder);
  }

  synchronized boolean stopVariant(UUID streamSessionId, String variantLabel, UUID attemptId) {
    requireStarted();
    return control.stopVariant(streamSessionId, variantLabel, attemptId);
  }

  // Not under this monitor: a dispatch can hold it while it waits for a worker connection whose
  // publication holds that connection's monitor through file I/O, and a pause command must not
  // wait for either. The connection serializes its own sends.
  void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    requireStarted();
    control.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  // Not under this monitor, for the same reason as yieldToSeek.
  void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    requireStarted();
    control.holdBack(target, releaseAfterByJobAttempt);
  }

  synchronized void stopStreamSession(UUID streamSessionId) {
    requireStarted();
    control.stopStreamSession(streamSessionId);
  }

  synchronized void destroyStreamSession(UUID streamSessionId) {
    requireStarted();
    control.destroyStreamSession(streamSessionId);
  }

  synchronized boolean isRunning(UUID streamSessionId, String variantLabel) {
    requireStarted();
    return control.isRunning(streamSessionId, variantLabel);
  }

  synchronized Optional<ExecutionTargetId> runningExecutionTarget(
      UUID streamSessionId, String variantLabel) {
    requireStarted();
    return control.runningExecutionTarget(streamSessionId, variantLabel);
  }

  synchronized Optional<TranscodeFailure> terminalFailure(UUID streamSessionId) {
    requireStarted();
    return jobs.terminalFailure(streamSessionId);
  }

  synchronized boolean hasHardwareEncoderFailed(UUID streamSessionId, String variantLabel) {
    requireStarted();
    return jobs.hasHardwareEncoderFailed(streamSessionId, variantLabel);
  }

  synchronized Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId) {
    requireStarted();
    return jobs.refusedCopyStart(jobAttemptId);
  }

  synchronized boolean hasConnectedWorker(UUID sourceNamespaceId) {
    requireStarted();
    return placement.hasConnectedWorker(sourceNamespaceId);
  }

  synchronized List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(
      UUID sourceNamespaceId) {
    requireStarted();
    return placement.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId);
  }

  synchronized List<WorkerVideoCopySupport> videoCopySupportByWorker(UUID sourceNamespaceId) {
    requireStarted();
    return placement.videoCopySupportByWorker(sourceNamespaceId);
  }

  synchronized boolean deliversAudioRenditions(@NonNull UUID sourceNamespaceId) {
    requireStarted();
    return placement.deliversAudioRenditions(sourceNamespaceId);
  }

  synchronized EncoderInventory encoders(
      UUID sourceNamespaceId, @NonNull EncoderInventory.Scope scope) {
    requireStarted();
    return placement.encoders(sourceNamespaceId, scope);
  }

  synchronized boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    requireStarted();
    return probes.hasProbeWorker(sourceNamespaceId, probeVersion);
  }

  synchronized int availableSlots(UUID sourceNamespaceId) {
    requireStarted();
    return placement.availableSlots(sourceNamespaceId);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  synchronized int availableSlots(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.availableSlots(sourceNamespaceId, decision, pinnedEncoder);
  }

  private void requireStarted() {
    if (!started) {
      throw new IllegalStateException("Worker session server is not started");
    }
  }

  void beginShutdown() {
    probes.beginShutdown();
  }

  @Override
  @Locked.Write("lifecycle")
  public synchronized void close() {
    if (listener != null) {
      listener.close();
    }

    connections.close();
    started = false;
  }
}
