package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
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
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;

/**
 * The worker sessions of one server, and what the server asks of their workers. The listener serves
 * the sessions' gRPC service from start until close; before start, the sessions refuse work.
 */
public final class WorkerSessions
    implements AutoCloseable, ApplicationListener<ContextClosedEvent> {

  /** Serves the worker session gRPC service until it closes. */
  interface Listener {
    void serve(WorkerSessionGrpcService service) throws IOException;

    void close();
  }

  private final WorkerSessionServerConfiguration configuration;
  private final SegmentStore segmentStore;
  private final Listener listener;
  private final HeldSegmentRequests heldSegmentRequests;
  private final LiveWorkerConnectionRegistry connections;
  private final WorkerPlacement placement;
  private final PlaybackControl control;
  private final JobAttempts jobs;
  private final WorkerProbes probes;
  private final SubtitleExtractionAttempts subtitles;
  private final WorkerSessionGrpcService.Routes routes;

  // Start and close take this monitor first. Named dispatch takes only the read lock
  // through the membership check, so one slow worker cannot hold up another. Fairness keeps
  // new dispatches behind a queued close.
  @SuppressWarnings("java:S1068") // Lombok's @Locked.Read and @Locked.Write use this field by name.
  private final ReadWriteLock lifecycle = new ReentrantReadWriteLock(true);

  // startSubtitleExtraction, yieldToSeek, holdBack and isRunningWithoutKnownFailure take neither
  // the sessions monitor nor the lifecycle lock, so none waits while a segment publication delays
  // a holder of the monitor. The state lock is innermost and covers only the read or write.
  private final Object stateLock = new Object();
  private State state = State.STOPPED;

  private enum State {
    STOPPED,
    STARTED
  }

  @Builder
  public WorkerSessions(
      @NonNull WorkerSessionServerConfiguration configuration,
      @NonNull Listener listener,
      @NonNull SegmentStore segmentStore,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.configuration = configuration;
    this.listener = listener;
    this.segmentStore = segmentStore;
    heldSegmentRequests = new HeldSegmentRequests(meterRegistry);
    jobs = new JobAttempts(heldSegmentRequests, meterRegistry);
    var probeAttempts = new ProbeAttempts(meterRegistry, eventPublisher);
    var capacityMeters = new WorkerCapacityMeters(meterRegistry);
    subtitles = new SubtitleExtractionAttempts(configuration.subtitleExtractionTimeout());
    connections =
        LiveWorkerConnectionRegistry.builder()
            .configuration(configuration)
            .jobAttempts(jobs)
            .probeAttempts(probeAttempts)
            .subtitleExtractions(subtitles)
            .capacityMeters(capacityMeters)
            .build();
    placement = new WorkerPlacement(connections, jobs);
    control = new PlaybackControl(connections, jobs, meterRegistry);
    probes = new WorkerProbes(connections, probeAttempts, configuration);
    var reports =
        JobAttemptEvents.builder()
            .registry(connections)
            .jobAttempts(jobs)
            .heldRequests(heldSegmentRequests)
            .eventPublisher(eventPublisher)
            .meterRegistry(meterRegistry)
            .build();
    var uploads =
        WorkerUploads.builder()
            .registry(connections)
            .jobAttempts(jobs)
            .reports(reports)
            .heldRequests(heldSegmentRequests)
            .eventPublisher(eventPublisher)
            .capacityMeters(capacityMeters)
            .containedFailures(new ContainedFailureMetrics(meterRegistry))
            .startReportTimeoutNanos(configuration.startReportTimeout().toNanos())
            .build();
    var events =
        WorkerSessionEvents.builder()
            .connections(connections)
            .reports(reports)
            .placement(placement)
            .probes(probes)
            .subtitles(subtitles)
            .eventPublisher(eventPublisher)
            .build();
    routes =
        WorkerSessionGrpcService.Routes.builder()
            .events(events)
            .uploads(uploads)
            .probes(probes)
            .subtitles(
                new WorkerSubtitleReports(
                    connections, subtitles, configuration.subtitleReportLimits()))
            .build();
  }

  @Locked.Write("lifecycle")
  public synchronized void start() throws IOException {
    if (state() == State.STARTED) {
      throw new IllegalStateException("Worker session server is already started");
    }

    var service = new WorkerSessionGrpcService(routes, segmentStore);
    try {
      listener.serve(service);

      moveTo(State.STARTED);
    } finally {
      if (state() != State.STARTED) {
        close();
      }
    }
  }

  /**
   * The segment requests held until a worker of these sessions stores their segment. A stored
   * segment or an ended job attempt wakes the requests held on its variant.
   */
  public HeldSegmentRequests heldSegmentRequests() {
    return heldSegmentRequests;
  }

  /**
   * Returns the job attempt that a worker accepted, or empty when no worker accepts the job. Throws
   * {@link NoFreeJobSlotException} instead when every worker that could run the job has no free job
   * slot.
   */
  public synchronized Optional<JobDispatch.Dispatched> dispatch(
      @NonNull StreamSessionJob job, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.dispatch(job, pinnedEncoder);
  }

  /**
   * Use fresh attempt IDs. Reuse on one session is ambiguous even after an answered report. Returns
   * a refusal if no worker accepts. The first report message ends the probe deadline. Cancelling
   * requests a stop. Grace expiry fences the session even if the write stalls.
   */
  public synchronized ProbeDispatch dispatchProbe(ProbeRequest request) {
    requireStarted();
    return probes.dispatchProbe(request);
  }

  /**
   * The most keyframe intervals, summed over its measured streams, that one probe report may hold.
   * The server states the same limit to each worker when it accepts the worker session.
   */
  public int measuredKeyframeIntervalLimit() {
    return configuration.probeReportLimits().measuredKeyframeIntervalLimit();
  }

  /**
   * The probe capacity of the connected workers that run probes of the version in the namespace.
   * Sessions that have not started have no connected worker. The read never waits for a dispatch or
   * a segment publication.
   */
  public ProbeCapacity probeCapacity(UUID sourceNamespaceId, int probeVersion) {
    return probes.probeCapacity(sourceNamespaceId, probeVersion);
  }

  /**
   * Sends the attempt to a worker that runs its version, holds its source namespace and has a free
   * unit, or answers empty. Its report goes to the target. The subtitle extraction timeout ends the
   * attempt without a report and tells its worker to cancel it.
   */
  Optional<SubtitleExtractionAttempts.Running> startSubtitleExtraction(
      SubtitleExtractionRequest request, SubtitleReportTarget target) {
    requireStarted();
    return subtitles.start(request, target);
  }

  /**
   * The subtitle extraction capacity of the connected workers that run the version in the
   * namespace. Sessions that have not started have no connected worker.
   */
  public SubtitleExtractionCapacity subtitleExtractionCapacity(
      UUID sourceNamespaceId, int subtitleExtractionVersion) {
    return subtitles.capacity(sourceNamespaceId, subtitleExtractionVersion);
  }

  @Locked.Read("lifecycle")
  public JobDispatch dispatchTo(
      ExecutionTargetId target,
      @NonNull StreamSessionJob job,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.dispatchTo(target, job, pinnedEncoder);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public synchronized Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.eligibleWorkers(sourceNamespaceId, decision, pinnedEncoder);
  }

  public synchronized boolean stopVariant(
      @NonNull StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    requireStarted();
    return control.stopVariant(registration, variantLabel, attemptId);
  }

  public synchronized boolean stopLeftVariant(@NonNull LeftVariantStop stop) {
    requireStarted();
    return control.stopLeftVariant(stop);
  }

  // Not under this monitor: a stop can hold it while it waits for a segment publication, which
  // holds the job attempt's operation lock through file I/O, and a pause command must not wait
  // for it. The connection serializes its own sends.
  public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    requireStarted();
    control.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  // Not under this monitor, for the same reason as yieldToSeek.
  public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    requireStarted();
    control.holdBack(target, releaseAfterByJobAttempt);
  }

  public synchronized void stopStreamSession(@NonNull StreamSessionRegistration registration) {
    requireStarted();
    control.stopStreamSession(registration);
  }

  public synchronized void stopStreamSessionAndForgetFailures(
      @NonNull StreamSessionRegistration registration) {
    requireStarted();
    control.stopStreamSessionAndForgetFailures(registration);
  }

  public synchronized boolean isRunning(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    requireStarted();
    return control.isRunning(registration, variantLabel);
  }

  // Not under this monitor: a request that only waits for the job attempt must not wait for another
  // stream session's dispatch. A reported failure is recorded before its job attempt stops running.
  public boolean isRunningWithoutKnownFailure(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    requireStarted();
    return control.isRunning(registration, variantLabel)
        && jobs.terminalFailure(registration).isEmpty()
        && !jobs.hasHardwareEncoderFailed(registration, variantLabel);
  }

  public synchronized Optional<ExecutionTargetId> runningExecutionTarget(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    requireStarted();
    return control.runningExecutionTarget(registration, variantLabel);
  }

  public synchronized Optional<TranscodeFailure> terminalFailure(
      @NonNull StreamSessionRegistration registration) {
    requireStarted();
    return jobs.terminalFailure(registration);
  }

  public synchronized boolean hasHardwareEncoderFailed(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    requireStarted();
    return jobs.hasHardwareEncoderFailed(registration, variantLabel);
  }

  public synchronized Optional<ExecutionTargetId> refusedCopyStart(
      @NonNull StreamSessionRegistration registration, UUID jobAttemptId) {
    requireStarted();
    return jobs.refusedCopyStart(registration, jobAttemptId);
  }

  public synchronized Optional<ExecutionTargetId> takeRefusedEncodeStart(
      @NonNull StreamSessionRegistration registration, UUID jobAttemptId) {
    requireStarted();
    return jobs.takeRefusedEncodeStart(registration, jobAttemptId);
  }

  public synchronized boolean hasConnectedWorker(UUID sourceNamespaceId) {
    requireStarted();
    return placement.hasConnectedWorker(sourceNamespaceId);
  }

  public synchronized List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(
      UUID sourceNamespaceId) {
    requireStarted();
    return placement.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId);
  }

  public synchronized List<WorkerVideoCopySupport> videoCopySupportByWorker(
      UUID sourceNamespaceId) {
    requireStarted();
    return placement.videoCopySupportByWorker(sourceNamespaceId);
  }

  public synchronized boolean deliversAudioRenditions(@NonNull UUID sourceNamespaceId) {
    requireStarted();
    return placement.deliversAudioRenditions(sourceNamespaceId);
  }

  public synchronized EncoderInventory encoders(
      UUID sourceNamespaceId, @NonNull EncoderInventory.Scope scope) {
    requireStarted();
    return placement.encoders(sourceNamespaceId, scope);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public synchronized EncoderInventory encoders(
      UUID sourceNamespaceId,
      @NonNull EncoderInventory.Scope scope,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision) {
    requireStarted();
    return placement.encoders(sourceNamespaceId, scope, decision);
  }

  /** Whether a connected worker can read the source namespace and probe at the version. */
  public synchronized boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    requireStarted();
    return probes.hasProbeWorker(sourceNamespaceId, probeVersion);
  }

  public synchronized int availableSlots(UUID sourceNamespaceId) {
    requireStarted();
    return placement.availableSlots(sourceNamespaceId);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public synchronized int availableSlots(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.availableSlots(sourceNamespaceId, decision, pinnedEncoder);
  }

  private void requireStarted() {
    if (state() != State.STARTED) {
      throw new IllegalStateException("Worker session server is not started");
    }
  }

  private State state() {
    synchronized (stateLock) {
      return state;
    }
  }

  private void moveTo(State next) {
    synchronized (stateLock) {
      state = next;
    }
  }

  /**
   * Starts the server's shutdown before Spring stops the schedulers, so each probe they cancel
   * tells its worker that the server is shutting down; a timed-out probe keeps its reason. Held
   * segment requests end as cancelled before the web server waits for its requests.
   */
  @Override
  public void onApplicationEvent(ContextClosedEvent event) {
    probes.beginShutdown();
    heldSegmentRequests.wakeEveryRequestForShutdown();
  }

  @Override
  @Locked.Write("lifecycle")
  public synchronized void close() {
    listener.close();
    connections.close();
    moveTo(State.STOPPED);
  }
}
