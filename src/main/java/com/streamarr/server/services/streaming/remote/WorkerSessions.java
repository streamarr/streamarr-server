package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.JobAttemptDescriber;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.PlaybackLock;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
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

  private static final String LOCK_WAIT_METRIC = "streamarr.streaming.worker_sessions_lock_wait";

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
  private final MeterRegistry meterRegistry;
  private final Timer lockWaits;

  // Start and close take this monitor first. Named dispatch takes only the read lock
  // through the membership check, so one slow worker cannot hold up another. Fairness keeps
  // new dispatches behind a queued close.
  @SuppressWarnings("java:S1068") // Lombok's @Locked.Read and @Locked.Write use this field by name.
  private final ReadWriteLock lifecycle = new ReentrantReadWriteLock(true);

  // startSubtitleExtraction, describe, yieldToSeek, holdBack and isRunningWithoutKnownFailure take
  // neither the sessions monitor nor the lifecycle lock, so none waits while a worker's stream
  // delays a holder of the monitor. The state lock is innermost and covers only the read or write.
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
      @NonNull Predicate<StreamSessionRegistration> stillRegistered,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.configuration = configuration;
    this.listener = listener;
    this.segmentStore = segmentStore;
    this.meterRegistry = meterRegistry;
    lockWaits =
        Timer.builder(LOCK_WAIT_METRIC)
            .description("How long a thread waited for the lock around all worker sessions")
            .register(meterRegistry);
    heldSegmentRequests = new HeldSegmentRequests(meterRegistry);
    jobs = new JobAttempts(heldSegmentRequests, eventPublisher, meterRegistry);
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
            .stillRegistered(stillRegistered)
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

  public void start() throws IOException {
    withMonitor(() -> {
      startServing();
      return null;
    });
  }

  @Locked.Write("lifecycle")
  private void startServing() throws IOException {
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
  public Optional<JobDispatch.Dispatched> dispatch(
      @NonNull StreamSessionJob job, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return whileStarted(() -> placement.dispatch(job, pinnedEncoder));
  }

  /**
   * Use fresh attempt IDs. Reuse on one session is ambiguous even after an answered report. Returns
   * a refusal if no worker accepts. The first report message ends the probe deadline. Cancelling
   * requests a stop. Grace expiry fences the session even if the write stalls.
   */
  public ProbeDispatch dispatchProbe(ProbeRequest request) {
    return whileStarted(() -> probes.dispatchProbe(request));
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
  public Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return whileStarted(
        () -> placement.eligibleWorkers(sourceNamespaceId, decision, pinnedEncoder));
  }

  public boolean stopVariant(
      @NonNull StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    return whileStarted(() -> control.stopVariant(registration, variantLabel, attemptId));
  }

  public boolean stopLeftVariant(@NonNull LeftVariantStop stop) {
    return whileStarted(() -> control.stopLeftVariant(stop));
  }

  // Not under this monitor: a slow connection to one worker must not delay another viewer. Sessions
  // that have stopped run no job attempt to describe.
  public void describe(@NonNull UUID jobAttemptId, @NonNull JobAttemptDescriber describer) {
    jobs.describe(jobAttemptId, describer);
  }

  // Not under this monitor: a caller can hold the pause lock, and the answer never changes for a
  // connected worker.
  public boolean choosesPausesAndMakesRoom(ExecutionTargetId target) {
    return control.choosesPausesAndMakesRoom(target);
  }

  // Not under this monitor: a dispatch or a stop can hold it while it waits for another worker's
  // stream, and a pause command must not wait for that. The connection serializes its own sends.
  public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    requireStarted();
    control.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  // Not under this monitor, for the same reason as yieldToSeek.
  public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    requireStarted();
    control.holdBack(target, releaseAfterByJobAttempt);
  }

  public void stopStreamSession(@NonNull StreamSessionRegistration registration) {
    whileStarted(() -> control.stopStreamSession(registration));
  }

  public void stopStreamSessionAndForgetFailures(@NonNull StreamSessionRegistration registration) {
    whileStarted(() -> control.stopStreamSessionAndForgetFailures(registration));
  }

  public boolean isRunning(@NonNull StreamSessionRegistration registration, String variantLabel) {
    return whileStarted(() -> control.isRunning(registration, variantLabel));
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

  // Not under this monitor, for the same reason.
  public boolean hasStarted(@NonNull UUID jobAttemptId) {
    return jobs.hasStarted(jobAttemptId);
  }

  public Optional<ExecutionTargetId> runningExecutionTarget(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    return whileStarted(() -> control.runningExecutionTarget(registration, variantLabel));
  }

  public Optional<TranscodeFailure> terminalFailure(
      @NonNull StreamSessionRegistration registration) {
    return whileStarted(() -> jobs.terminalFailure(registration));
  }

  public boolean hasHardwareEncoderFailed(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    return whileStarted(() -> jobs.hasHardwareEncoderFailed(registration, variantLabel));
  }

  public Optional<ExecutionTargetId> refusedCopyStart(
      @NonNull StreamSessionRegistration registration, UUID jobAttemptId) {
    return whileStarted(() -> jobs.refusedCopyStart(registration, jobAttemptId));
  }

  public Optional<ExecutionTargetId> takeStartRefusedAsFull(
      @NonNull StreamSessionRegistration registration, UUID jobAttemptId) {
    return whileStarted(() -> jobs.takeStartRefusedAsFull(registration, jobAttemptId));
  }

  public Optional<ExecutionTargetId> takeStopToMakeRoom(
      @NonNull StreamSessionRegistration registration, UUID jobAttemptId) {
    return whileStarted(() -> jobs.takeStopToMakeRoom(registration, jobAttemptId));
  }

  public boolean hasConnectedWorker(UUID sourceNamespaceId) {
    return whileStarted(() -> placement.hasConnectedWorker(sourceNamespaceId));
  }

  public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(
      UUID sourceNamespaceId) {
    return whileStarted(() -> placement.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId));
  }

  public List<WorkerVideoCopySupport> videoCopySupportByWorker(UUID sourceNamespaceId) {
    return whileStarted(() -> placement.videoCopySupportByWorker(sourceNamespaceId));
  }

  public boolean deliversAudioRenditions(@NonNull UUID sourceNamespaceId) {
    return whileStarted(() -> placement.deliversAudioRenditions(sourceNamespaceId));
  }

  public EncoderInventory encoders(UUID sourceNamespaceId, @NonNull EncoderInventory.Scope scope) {
    return whileStarted(() -> placement.encoders(sourceNamespaceId, scope));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public EncoderInventory encoders(
      UUID sourceNamespaceId,
      @NonNull EncoderInventory.Scope scope,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision) {
    return whileStarted(() -> placement.encoders(sourceNamespaceId, scope, decision));
  }

  /** Whether a connected worker can read the source namespace and probe at the version. */
  public boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    return whileStarted(() -> probes.hasProbeWorker(sourceNamespaceId, probeVersion));
  }

  public int availableSlots(UUID sourceNamespaceId) {
    return whileStarted(() -> placement.availableSlots(sourceNamespaceId));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public int availableSlots(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return whileStarted(() -> placement.availableSlots(sourceNamespaceId, decision, pinnedEncoder));
  }

  private void whileStarted(Runnable action) {
    whileStarted(() -> {
      action.run();
      return null;
    });
  }

  private <T> T whileStarted(Supplier<T> action) {
    return withMonitor(() -> {
      requireStarted();
      return action.get();
    });
  }

  // The only place that takes this monitor.
  private <T, X extends Exception> T withMonitor(ScopedValue.CallableOp<T, X> action) throws X {
    var holding = PlaybackLock.WORKER_SESSIONS.beforeTaking(this);
    var wait = Timer.start(meterRegistry);
    synchronized (this) {
      wait.stop(lockWaits);
      return holding.call(action);
    }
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
  public void close() {
    withMonitor(() -> {
      stopServing();
      return null;
    });
  }

  @Locked.Write("lifecycle")
  private void stopServing() {
    listener.close();
    connections.close();
    moveTo(State.STOPPED);
  }
}
