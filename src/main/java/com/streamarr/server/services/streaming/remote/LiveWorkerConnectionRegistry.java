package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.server.services.streaming.remote.protocol.ProtoUuid;
import com.streamarr.server.services.streaming.remote.protocol.RemoteBitstreamRewriteMapper;
import com.streamarr.server.services.streaming.remote.protocol.RemoteImageSubtitleFormatMapper;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportAdmission;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportSessions;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.AudioMode;
import com.streamarr.transcode.v1.BackgroundProbeCapacityControl;
import com.streamarr.transcode.v1.CancelProbeCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.HoldBackCommand;
import com.streamarr.transcode.v1.HoldBackJobAttempts;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptProgress;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.PauseJobAttempts;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptReportMetadata;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeCancelReason;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.ReleaseHeldBackJobAttempts;
import com.streamarr.transcode.v1.ResumePausedJobAttempts;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.SourceStreamWithoutSamples;
import com.streamarr.transcode.v1.StartProbeCommand;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.StopVariantCommand;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCopyFeature;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import com.streamarr.transcode.v1.YieldToSeekCommand;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

@Slf4j
final class LiveWorkerConnectionRegistry implements SubtitleReportSessions {

  private static final String INITIALIZATION_SEGMENT_MISMATCH_METRIC =
      "streamarr.streaming.initialization_segment_mismatches";
  private static final String ENCODER_BACKEND_MISMATCH_METRIC =
      "streamarr.streaming.encoder_backend_mismatches";
  private static final String DEFERRED_PROBES_METRIC = "streamarr.probes.deferred";
  private static final String UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC =
      "streamarr.streaming.unknown_job_attempt_reports";
  private static final String YIELD_COMMANDS_METRIC = "streamarr.streaming.seek_yield_commands";
  private static final String HOLD_BACK_COMMANDS_METRIC = "streamarr.streaming.hold_back_commands";
  private static final String TERMINAL_JOB_ATTEMPT_FAILURES_METRIC =
      "streamarr.streaming.terminal_job_attempt_failures";
  // A probe refused for one of these reasons runs again later, when a worker can take it.
  private static final Set<ProbeRefusal> WAITING_FOR_WORKER =
      EnumSet.of(
          ProbeRefusal.WORKERS_BUSY,
          ProbeRefusal.NO_COMPATIBLE_WORKER,
          ProbeRefusal.NO_CONNECTED_WORKER);
  private static final Duration DEFERRAL_WARNING_INTERVAL = Duration.ofMinutes(1);
  // A worker ignores a hold or pause whose release time or hold limit is longer than this.
  private static final Duration LONGEST_WORKER_DELAY = Duration.ofNanos(Long.MAX_VALUE);
  private static final Executor PROBE_DEADLINE_CALLBACKS =
      command -> Thread.ofVirtual().name("worker-probe-deadline").start(command);
  // Ends the open report call of a probe attempt that ended with its worker session.
  private static final Status WORKER_SESSION_ENDED =
      Status.PERMISSION_DENIED.withDescription("Worker session ended");
  // Ends the open report call of a probe attempt that its worker ended without a probe report. A
  // report call whose first message arrives after that end gets the same code.
  private static final Status ENDED_WITHOUT_REPORT =
      Status.PERMISSION_DENIED.withDescription(
          "Worker ended the probe attempt without a probe report");
  private final long probeTimeoutNanos;
  private final long keyframeScanTimeoutNanos;
  private final long bitrateScanChunkTimeoutNanos;
  private final long probeCancellationTimeoutNanos;
  private final long startReportTimeoutNanos;
  private final ProbeReportLimits probeReportLimits;
  private final SubtitleReportLimits subtitleReportLimits;
  private final SubtitleExtractionAttempts subtitleExtractions;
  private final Counter initializationSegmentMismatches;
  private final Counter encoderBackendMismatches;
  private final Counter unknownJobAttemptReports;
  private final Counter yieldCommands;
  private final Counter holdBackCommands;
  private final ContainedFailureMetrics containedFailures;
  private final HeldSegmentRequests heldRequests;
  private final ApplicationEventPublisher eventPublisher;
  private final MeterRegistry meterRegistry;
  private final WorkerCapacityMeters capacityMeters;
  private final ProbeDeferralWarnings deferralWarnings =
      new ProbeDeferralWarnings(DEFERRAL_WARNING_INTERVAL);
  private volatile boolean shuttingDown;

  @Builder
  LiveWorkerConnectionRegistry(
      @NonNull WorkerSessionServerConfiguration configuration,
      @NonNull MeterRegistry meterRegistry,
      @NonNull HeldSegmentRequests heldRequests,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
    this.heldRequests = heldRequests;
    this.meterRegistry = meterRegistry;
    probeTimeoutNanos = configuration.probeTimeout().toNanos();
    keyframeScanTimeoutNanos = configuration.keyframeScanTimeout().toNanos();
    bitrateScanChunkTimeoutNanos = configuration.bitrateScanChunkTimeout().toNanos();
    probeCancellationTimeoutNanos = configuration.probeCancellationTimeout().toNanos();
    startReportTimeoutNanos = configuration.startReportTimeout().toNanos();
    probeReportLimits = configuration.probeReportLimits();
    subtitleReportLimits = configuration.subtitleReportLimits();
    subtitleExtractions = new SubtitleExtractionAttempts(configuration.subtitleExtractionTimeout());
    initializationSegmentMismatches =
        Counter.builder(INITIALIZATION_SEGMENT_MISMATCH_METRIC)
            .description(
                "Initialization segment uploads refused because they differ from the one stored"
                    + " for the variant")
            .register(meterRegistry);
    encoderBackendMismatches =
        Counter.builder(ENCODER_BACKEND_MISMATCH_METRIC)
            .description(
                "Job attempts stopped because the worker reported an encoder backend other than"
                    + " the one pinned for the variant")
            .register(meterRegistry);
    unknownJobAttemptReports =
        Counter.builder(UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC)
            .description(
                "Reports that a job attempt completed, stopped or failed, for a job attempt that"
                    + " the worker's current session neither runs nor was told to stop")
            .register(meterRegistry);
    yieldCommands =
        Counter.builder(YIELD_COMMANDS_METRIC)
            .description("Yield-to-seek commands that reached a worker's session stream")
            .register(meterRegistry);
    holdBackCommands =
        Counter.builder(HOLD_BACK_COMMANDS_METRIC)
            .description("Hold-back commands that reached a worker's session stream")
            .register(meterRegistry);
    containedFailures = new ContainedFailureMetrics(meterRegistry);
    capacityMeters = new WorkerCapacityMeters(meterRegistry);
  }

  private final ConcurrentHashMap<UUID, WorkerConnection> connections = new ConcurrentHashMap<>();
  private final Map<UUID, TranscodeFailure> terminalFailures = new ConcurrentHashMap<>();
  // The labels of each stream session's variants whose hardware encoder failed (ADR 0044).
  private final Map<UUID, Set<String>> hardwareEncoderFailures = new ConcurrentHashMap<>();
  // Keyed by job attempt. Each entry lasts until its stream session is destroyed.
  private final Map<UUID, RefusedCopyStart> refusedCopyStarts = new ConcurrentHashMap<>();
  private final Map<UUID, CompletableFuture<ProbeAttemptReport>> pendingProbes =
      new ConcurrentHashMap<>();

  synchronized UUID register(
      UUID workerId,
      WorkerRegistration registration,
      StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    var connection = new WorkerConnection(UUID.randomUUID(), registration, responseObserver);
    WorkerConnection replaced;
    List<VariantJob> abandonedJobs;
    synchronized (connection) {
      replaced = connections.put(workerId, connection);
      try {
        connection.accept(registration);
      } catch (RuntimeException e) {
        rollbackRegistration(workerId, connection, replaced);
        throw e;
      }

      abandonedJobs = replaced == null ? List.of() : replaced.abandonAllJobsWithoutWaiting();
    }
    warnIfNoBackgroundProbeCapacity(workerId, registration.getBackgroundProbeCapacity());
    capacityMeters.connected(workerId, connection);
    warnIfMissingEncoders(workerId, connection);
    if (replaced == null) {
      log.info(
          "Worker {} connected with {} playback slots, {} playback probes, {} background probes"
              + " ({}) and {} keyframe packet scans",
          workerId,
          registration.getAvailableSlots(),
          registration.getPlaybackProbeCapacity(),
          registration.getBackgroundProbeCapacity(),
          registration.getBackgroundProbeCapacityControl(),
          registration.getKeyframePacketScanCapacity());
      return connection.workerSessionId();
    }

    replaced.closeAsReplaced();
    abandonedJobs.forEach(job -> logAbandonedJob(job, "replaced"));
    log.warn(
        "Worker {} reconnected; abandoning {} active variant job(s) from its previous"
            + " connection",
        workerId,
        abandonedJobs.size());
    return connection.workerSessionId();
  }

  private static void warnIfMissingEncoders(UUID workerId, WorkerConnection connection) {
    var missing =
        new WorkerVerifiedCodecFamilies(workerId, connection.verifiedVideoCodecFamilies())
            .missingCodecFamilies();
    if (missing.isEmpty()) {
      return;
    }

    log.warn(
        "Worker {} has no worker-verified encoder for codec families {}, which the server encodes;"
            + " run the pinned worker image or rebuild its FFmpeg with them, then restart the"
            + " worker",
        workerId,
        missing);
  }

  private static void warnIfNoBackgroundProbeCapacity(UUID workerId, int backgroundProbeCapacity) {
    if (backgroundProbeCapacity == 0) {
      log.warn(
          "Worker {} grants a background probe capacity of 0, so it receives no background probes",
          workerId);
    }
  }

  /**
   * Replaces the background probe capacity and keyframe packet scan capacity of the worker's
   * current session. Probes that already run keep running. Returns false, and changes nothing, when
   * the report comes from a session that is no longer current.
   */
  boolean tryChangeProbeCapacity(
      UUID workerId, UUID workerSessionId, ProbeCapacityChanged changed) {
    var connection = currentConnection(workerId, workerSessionId);
    if (connection.isEmpty()) {
      return false;
    }

    connection.get().changeProbeCapacity(changed);
    log.debug(
        "Worker {} changed its background probe capacity to {} and its keyframe packet scan"
            + " capacity to {}",
        workerId,
        changed.getBackgroundProbeCapacity(),
        changed.getKeyframePacketScanCapacity());
    return true;
  }

  private void rollbackRegistration(
      UUID workerId, WorkerConnection connection, WorkerConnection replaced) {
    subtitleExtractions.disconnect(connection.workerSessionId());
    if (replaced == null) {
      connections.remove(workerId, connection);
      return;
    }

    connections.replace(workerId, connection, replaced);
  }

  synchronized void disconnect(UUID workerId, UUID workerSessionId) {
    var connection = connections.get(workerId);
    if (connection != null
        && connection.workerSessionId().equals(workerSessionId)
        && connections.remove(workerId, connection)) {
      capacityMeters.disconnected(workerId, connection);
      connection
          .abandonAllJobsWithoutWaiting()
          .forEach(job -> logAbandonedJob(job, "disconnected"));
      log.info("Worker {} disconnected", workerId);
    }
  }

  Optional<VariantDispatch> dispatch(VariantJob job) {
    return dispatchToFirst(job, Optional.empty());
  }

  // Every later job attempt of a pinned variant runs only where its encoder backend runs.
  Optional<VariantDispatch> dispatch(VariantJob job, WorkerVerifiedEncoder pinnedEncoder) {
    return dispatchToFirst(job, Optional.of(pinnedEncoder));
  }

  private Optional<VariantDispatch> dispatchToFirst(
      VariantJob job, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var candidates =
        preferredWorkersFirst(
                connections.values().stream()
                    .filter(connection -> connection.runsPinnedEncoder(pinnedEncoder)),
                job.getDecision())
            .toList();
    for (var connection : candidates) {
      var dispatched = tryDispatchUnlessDisconnected(connection, job, pinnedEncoder);
      if (dispatched.isPresent()) {
        return dispatched;
      }
    }
    return Optional.empty();
  }

  ProbeDispatch dispatchProbe(ProbeRequest request) {
    var attemptId = request.getProbeAttemptId();
    if (request.getProbeVersion() == 0
        || !request.hasSource()
        || (attemptId.getMostSignificantBits() == 0 && attemptId.getLeastSignificantBits() == 0)) {
      return new ProbeDispatch.Refused(ProbeRefusal.INVALID_REQUEST);
    }

    var refusal = ProbeRefusal.NO_CONNECTED_WORKER;
    for (var connection : candidatesFor(ProbeKind.of(request))) {
      switch (connection.tryDispatchProbe(request)) {
        case ProbeDispatch.Dispatched dispatched when connections.containsValue(connection) -> {
          return dispatched;
        }
        case ProbeDispatch.Dispatched _ -> {
          connection.abandonProbe(fromProto(attemptId));
          refusal = refusal.mostSpecific(ProbeRefusal.WORKER_UNREACHABLE);
        }
        case ProbeDispatch.Refused(var reason) -> refusal = refusal.mostSpecific(reason);
      }
    }

    countIfWaitingForWorker(refusal);
    return new ProbeDispatch.Refused(refusal);
  }

  // A playback probe goes first to a worker with a free playback unit, leaving background units to
  // background probes. Each worker's free unit is read once, as probes start and finish
  // concurrently and a sort whose keys change mid-sort may throw.
  private List<WorkerConnection> candidatesFor(ProbeKind kind) {
    var candidates = List.copyOf(connections.values());
    if (kind != ProbeKind.PLAYBACK) {
      return candidates;
    }

    var byFreePlaybackUnit =
        candidates.stream()
            .collect(Collectors.partitioningBy(WorkerConnection::hasFreePlaybackProbeUnit));
    return Stream.concat(
            byFreePlaybackUnit.get(true).stream(), byFreePlaybackUnit.get(false).stream())
        .toList();
  }

  private void countIfWaitingForWorker(ProbeRefusal refusal) {
    if (!WAITING_FOR_WORKER.contains(refusal)) {
      return;
    }

    countDeferredProbe(refusal.name().toLowerCase(Locale.ROOT), refusal.description());
  }

  private void countDeferredProbe(String reason, String description) {
    meterRegistry.counter(DEFERRED_PROBES_METRIC, "reason", reason).increment();
    deferralWarnings
        .tryTakeDeferredCount(reason, System.nanoTime())
        .ifPresent(
            deferred ->
                log.warn(
                    "{} ({}), so probes wait. Probes deferred since the previous warning: {}",
                    description,
                    reason,
                    deferred));
  }

  /**
   * The probe capacity of the connected workers that run probes of the version in the namespace.
   */
  ProbeCapacity probeCapacity(UUID sourceNamespaceId, int probeVersion) {
    var sourceNamespace = toProto(sourceNamespaceId);
    var capacities =
        connections.values().stream()
            .filter(connection -> connection.canRunProbes(sourceNamespace, probeVersion))
            .map(WorkerConnection::probeCapacity)
            .toList();
    return capacities.stream().reduce(ProbeCapacity.NONE, ProbeCapacity::plus);
  }

  private void countIfNoFreeCapacity(ProbeAttemptResult result) {
    if (result.getFailure() == ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY) {
      countDeferredProbe(
          "no_free_capacity", "A worker had no free unit of the probe's capacity when it arrived");
    }
  }

  ProbeReportLimits probeReportLimits() {
    return probeReportLimits;
  }

  /** The subtitle extraction attempts of the worker sessions that this registry connects. */
  SubtitleExtractionAttempts subtitleExtractions() {
    return subtitleExtractions;
  }

  @Override
  public SubtitleReportLimits subtitleReportLimits() {
    return subtitleReportLimits;
  }

  /**
   * Decides whether a report call may report the subtitle extraction attempt that its metadata
   * names: an attempt of the authenticated worker's live session that no other call reports.
   */
  @Override
  public SubtitleReportAdmission admitSubtitleReport(
      UUID authenticatedWorkerId,
      SubtitleExtractionAttemptReportMetadata metadata,
      ReportCall reportCall) {
    var connection = connections.get(authenticatedWorkerId);
    if (connection == null
        || !connection.isThisWorkerSession(metadata.getWorkerSessionId(), metadata.getWorker())) {
      return new SubtitleReportAdmission.NotOwned();
    }

    return subtitleExtractions.admitReport(
        connection.workerSessionId(),
        fromProto(metadata.getSubtitleExtractionAttemptId()),
        reportCall);
  }

  /**
   * Decides whether a report call may report the probe attempt its first message names: one the
   * worker's live session runs and no other call reports. Takes no monitor, so a report call never
   * waits for a publication or a dispatch.
   */
  ProbeReportAdmission admitProbeReport(
      UUID authenticatedWorkerId,
      ProbeAttemptReportMetadata metadata,
      Consumer<Status> endReportCall) {
    var connection = connections.get(authenticatedWorkerId);
    if (connection == null
        || !connection.isThisWorkerSession(metadata.getWorkerSessionId(), metadata.getWorker())) {
      return new ProbeReportAdmission.NotOwned();
    }

    return connection.admitProbeReport(fromProto(metadata.getProbeAttemptId()), endReportCall);
  }

  /**
   * Ends a probe attempt a worker reports ended without a probe report, as a lost worker's would: a
   * probe still awaiting its report fails for a retry. Returns false and changes nothing when the
   * reporting session did not start the attempt or it already ended.
   */
  boolean endProbeAttemptWithoutReport(UUID workerId, UUID workerSessionId, UUID probeAttemptId) {
    var connection = currentConnection(workerId, workerSessionId);
    return connection.isPresent() && connection.get().endProbeWithoutReport(probeAttemptId);
  }

  Optional<VariantDispatch> dispatchTo(ExecutionTargetId target, VariantJob job) {
    return dispatchTo(target, job, Optional.empty());
  }

  // The named target must advertise the pin too, whoever chose it.
  Optional<VariantDispatch> dispatchTo(
      ExecutionTargetId target, VariantJob job, WorkerVerifiedEncoder pinnedEncoder) {
    return dispatchTo(target, job, Optional.of(pinnedEncoder));
  }

  private Optional<VariantDispatch> dispatchTo(
      ExecutionTargetId target, VariantJob job, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return connections.values().stream()
        .filter(connection -> connection.executionTargetId().equals(target))
        .filter(connection -> connection.runsPinnedEncoder(pinnedEncoder))
        .findFirst()
        .flatMap(connection -> tryDispatchUnlessDisconnected(connection, job, pinnedEncoder));
  }

  /**
   * {@code tryDispatch} is synchronized, but a disconnect drains {@code activeVariants} without
   * that monitor, so the drain can land between the send and the put. The job would then be
   * orphaned: held by a dropped connection, never logged as abandoned.
   */
  private Optional<VariantDispatch> tryDispatchUnlessDisconnected(
      WorkerConnection connection, VariantJob job, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    var dispatched = connection.tryDispatch(job, pinnedEncoder);
    if (dispatched.isEmpty()) {
      return Optional.empty();
    }
    if (!connections.containsValue(connection)) {
      connection.releaseJobAttempt(fromProto(job.getJobAttemptId()));
      return Optional.empty();
    }
    return dispatched;
  }

  Set<ExecutionTargetId> eligibleWorkers(UUID sourceNamespaceId, TranscodeDecision decision) {
    return executionTargets(
        preferredWorkersFirst(
            connectionsFor(sourceNamespaceId).filter(connection -> connection.canEncode(decision)),
            decision));
  }

  // Every worker that advertises the pin runs the pinned encoder backend, so no worker comes first.
  Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId, TranscodeDecision decision, WorkerVerifiedEncoder pinnedEncoder) {
    return executionTargets(
        connectionsFor(sourceNamespaceId)
            .filter(connection -> connection.canEncodeOnPinnedEncoder(decision, pinnedEncoder)));
  }

  private Stream<WorkerConnection> connectionsFor(UUID sourceNamespaceId) {
    var sourceNamespace = toProto(sourceNamespaceId);
    return connections.values().stream()
        .filter(connection -> connection.canAccessSourceNamespace(sourceNamespace));
  }

  private static Set<ExecutionTargetId> executionTargets(
      Stream<WorkerConnection> eligibleConnections) {
    return eligibleConnections
        .map(WorkerConnection::executionTargetId)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  // A hardware encoder's worker takes each variant first, a software one only when no such worker
  // has a free slot (ADR 0009), and after a hardware failure the failed worker goes first (ADR
  // 0100). Each encoder is read once, as a start report can withdraw it mid-sort.
  private static Stream<WorkerConnection> preferredWorkersFirst(
      Stream<WorkerConnection> connections, TranscodeDecision decision) {
    var byPreference =
        connections.collect(
            Collectors.partitioningBy(connection -> connection.comesFirstFor(decision)));
    return Stream.concat(byPreference.get(true).stream(), byPreference.get(false).stream());
  }

  boolean stopVariant(UUID streamSessionId, String variantLabel) {
    for (var connection : connections.values()) {
      if (connection.stopVariant(streamSessionId, variantLabel)) {
        return true;
      }
    }
    return false;
  }

  void stopStreamSession(UUID streamSessionId) {
    connections.values().forEach(connection -> connection.stopStreamSession(streamSessionId));
  }

  void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    connections.values().stream()
        .filter(connection -> connection.executionTargetId().equals(target))
        .forEach(connection -> connection.yieldToSeek(jobAttemptIds, holdLimit));
  }

  void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    connections.values().stream()
        .filter(connection -> connection.executionTargetId().equals(target))
        .forEach(connection -> connection.holdBack(releaseAfterByJobAttempt));
  }

  synchronized void destroyStreamSession(UUID streamSessionId) {
    try {
      stopStreamSession(streamSessionId);
    } finally {
      terminalFailures.remove(streamSessionId);
      hardwareEncoderFailures.remove(streamSessionId);
      refusedCopyStarts
          .values()
          .removeIf(refusal -> refusal.streamSessionId().equals(streamSessionId));
    }
  }

  /** This warn is the only record an abandoned job leaves — nothing else persists it. */
  private void logAbandonedJob(VariantJob job, String reason) {
    log.warn(
        "Abandoning job attempt {} for stream session {} variant {} ({})",
        fromProto(job.getJobAttemptId()),
        fromProto(job.getStreamSessionId()),
        job.getVariant().getVariantLabel(),
        reason);
  }

  boolean isRunning(UUID streamSessionId, String variantLabel) {
    return connections.values().stream()
        .anyMatch(connection -> connection.isRunning(streamSessionId, variantLabel));
  }

  Optional<ExecutionTargetId> runningExecutionTarget(UUID streamSessionId, String variantLabel) {
    return connections.values().stream()
        .filter(connection -> connection.isRunning(streamSessionId, variantLabel))
        .map(WorkerConnection::executionTargetId)
        .findFirst();
  }

  boolean hasConnectedWorker(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).findAny().isPresent();
  }

  List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(UUID sourceNamespaceId) {
    var sourceNamespace = toProto(sourceNamespaceId);
    return connections.entrySet().stream()
        .filter(entry -> entry.getValue().canAccessSourceNamespace(sourceNamespace))
        .map(
            entry ->
                new WorkerVerifiedCodecFamilies(
                    entry.getKey(), entry.getValue().countedEncoders.keySet()))
        .toList();
  }

  List<WorkerVideoCopySupport> videoCopySupportByWorker(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).map(WorkerConnection::videoCopySupport).toList();
  }

  // A session delivers audio renditions when any connected worker of its source lists them, busy or
  // not (ADR 0043).
  boolean deliversAudioRenditions(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).anyMatch(WorkerConnection::deliversAudioRenditions);
  }

  List<WorkerVerifiedEncoder> encodableVideoEncoders(UUID sourceNamespaceId) {
    return encodersOfWorkersWithFreeSlot(sourceNamespaceId).toList();
  }

  List<WorkerVerifiedEncoder> verifiedVideoEncoders(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).flatMap(WorkerConnection::countedEncoders).toList();
  }

  List<WorkerVerifiedEncoder> encodableSoftwareVideoEncoders(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId)
        .filter(connection -> connection.availableSlots() > 0)
        .flatMap(WorkerConnection::softwareEncoders)
        .toList();
  }

  List<WorkerVerifiedEncoder> verifiedSoftwareVideoEncoders(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).flatMap(WorkerConnection::softwareEncoders).toList();
  }

  boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    return connectionsFor(sourceNamespaceId)
        .anyMatch(connection -> connection.probeVersions.contains(probeVersion));
  }

  Set<String> encodableVideoCodecFamilies(UUID sourceNamespaceId) {
    return encodersOfWorkersWithFreeSlot(sourceNamespaceId)
        .map(WorkerVerifiedEncoder::backend)
        .map(EncoderBackend::codecFamily)
        .collect(Collectors.toUnmodifiableSet());
  }

  Set<String> hardwareEncodableVideoCodecFamilies(UUID sourceNamespaceId) {
    return hardwareCodecFamilies(encodersOfWorkersWithFreeSlot(sourceNamespaceId));
  }

  Set<String> verifiedHardwareVideoCodecFamilies(UUID sourceNamespaceId) {
    return hardwareCodecFamilies(
        connectionsFor(sourceNamespaceId)
            .flatMap(connection -> connection.countedEncoders.values().stream()));
  }

  private static Set<String> hardwareCodecFamilies(Stream<WorkerVerifiedEncoder> encoders) {
    return encoders
        .map(WorkerVerifiedEncoder::backend)
        .filter(backend -> backend.kind() == EncoderBackend.Kind.HARDWARE)
        .map(EncoderBackend::codecFamily)
        .collect(Collectors.toUnmodifiableSet());
  }

  private Stream<WorkerVerifiedEncoder> encodersOfWorkersWithFreeSlot(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId)
        .filter(connection -> connection.availableSlots() > 0)
        .flatMap(connection -> connection.countedEncoders.values().stream());
  }

  private static boolean isCountedForEncodes(WorkerVerifiedEncoder encoder) {
    return encoder.backend().kind() == EncoderBackend.Kind.SOFTWARE || encoder.keyframeVerified();
  }

  private static boolean encodesVideo(TranscodeDecision decision) {
    return decision.getMode() == TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE
        || decision.getMode() == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE;
  }

  // A job attempt that copies the video, with or without an audio encode, takes no slot, as on the
  // worker. Any other job attempt takes one.
  private static boolean copiesVideo(TranscodeDecision decision) {
    return decision.getMode() == TranscodeMode.TRANSCODE_MODE_REMUX
        || decision.getMode() == TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE;
  }

  int availableSlots(UUID sourceNamespaceId) {
    return connectionsFor(sourceNamespaceId).mapToInt(WorkerConnection::availableSlots).sum();
  }

  // A copy needs no free slot, only a worker that can run it.
  int availableSlots(UUID sourceNamespaceId, TranscodeDecision decision) {
    var eligible =
        connectionsFor(sourceNamespaceId).filter(connection -> connection.canEncode(decision));
    if (!copiesVideo(decision)) {
      return eligible.mapToInt(WorkerConnection::availableSlots).sum();
    }

    if (eligible.findAny().isEmpty()) {
      return 0;
    }

    return TranscodeExecutor.UNBOUNDED_SLOTS;
  }

  int availableSlots(
      UUID sourceNamespaceId, TranscodeDecision decision, WorkerVerifiedEncoder pinnedEncoder) {
    return connectionsFor(sourceNamespaceId)
        .filter(connection -> connection.canEncodeOnPinnedEncoder(decision, pinnedEncoder))
        .mapToInt(WorkerConnection::availableSlots)
        .sum();
  }

  Optional<TranscodeFailure> terminalFailure(UUID streamSessionId) {
    return Optional.ofNullable(terminalFailures.get(streamSessionId));
  }

  boolean hasHardwareEncoderFailed(UUID streamSessionId, String variantLabel) {
    return hardwareEncoderFailures.getOrDefault(streamSessionId, Set.of()).contains(variantLabel);
  }

  Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId) {
    return Optional.ofNullable(refusedCopyStarts.get(jobAttemptId)).map(RefusedCopyStart::target);
  }

  private record RefusedCopyStart(UUID streamSessionId, ExecutionTargetId target) {}

  /** From this call on, a probe cancelled before its timeout tells its worker of the shutdown. */
  void beginShutdown() {
    shuttingDown = true;
  }

  synchronized void close() {
    var closed = List.copyOf(connections.values());
    connections.clear();
    closed.forEach(WorkerConnection::abandonAllJobsWithoutWaiting);
    terminalFailures.clear();
    hardwareEncoderFailures.clear();
    refusedCopyStarts.clear();
  }

  ReportedJobAttemptEnd failJobAttempt(
      UUID workerId, UUID workerSessionId, JobAttemptFailed failed) {
    var end = acceptJobAttemptFailure(workerId, workerSessionId, failed);
    countIfUnknown(end);
    if (end instanceof ReportedJobAttemptEnd.Released(var job)) {
      publishTerminalFailure(job, failed);
      publishHardwareEncoderFailure(job, failed);
    }

    return end;
  }

  private void publishHardwareEncoderFailure(VariantJob job, JobAttemptFailed failed) {
    if (!isHardwareEncoderFailure(job, failed)) {
      return;
    }

    publishHardwareEncoderFailedEvent(job);
  }

  private void publishHardwareEncoderFailedEvent(VariantJob job) {
    eventPublisher.publishEvent(
        HardwareEncoderFailedEvent.builder()
            .streamSessionId(fromProto(job.getStreamSessionId()))
            .jobAttemptId(fromProto(job.getJobAttemptId()))
            .variantLabel(job.getVariant().getVariantLabel())
            .build());
  }

  // The worker reports the failure only for an attempt on a hardware backend, and a software encode
  // never runs on one.
  private static boolean isHardwareEncoderFailure(VariantJob job, JobAttemptFailed failed) {
    return failed.getFailure() == JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED
        && encodesVideo(job.getDecision())
        && !job.getDecision().getVideo().getSoftwareEncoder();
  }

  /**
   * Replaces the encoders that a worker offers, as the worker reports when a hardware encoder fails
   * or passes its check again. A change that lists one codec family twice, or that names an ended
   * worker session, changes nothing.
   */
  boolean changeVideoEncoders(UUID workerId, UUID workerSessionId, VideoEncodersChanged changed) {
    var encoders = changed.getVideoEncodersList();
    if (listsOneCodecFamilyTwice(encoders)) {
      return false;
    }

    return currentConnection(workerId, workerSessionId)
        .map(connection -> connection.replaceVideoEncoders(encoders))
        .isPresent();
  }

  static boolean listsOneCodecFamilyTwice(List<WorkerVerifiedVideoEncoder> encoders) {
    return encoders.stream()
            .map(encoder -> encoder.getBackend().getCodecFamilyValue())
            .distinct()
            .count()
        < encoders.size();
  }

  private void publishTerminalFailure(VariantJob job, JobAttemptFailed failed) {
    var failure = WorkerConnection.terminalFailure(job, failed);
    if (failure.isEmpty()) {
      return;
    }

    meterRegistry
        .counter(
            TERMINAL_JOB_ATTEMPT_FAILURES_METRIC,
            "reason",
            failure.get().name().toLowerCase(Locale.ROOT))
        .increment();
    var streamSessionId = fromProto(job.getStreamSessionId());
    var jobAttemptId = fromProto(job.getJobAttemptId());
    var variantLabel = job.getVariant().getVariantLabel();
    log.warn(
        "Job attempt {} of variant {} of stream session {} failed with {}, which a replacement"
            + " attempt would repeat",
        jobAttemptId,
        variantLabel,
        streamSessionId,
        failure.get());
    if (WorkerConnection.isCopyOutputMismatch(job, failed)) {
      eventPublisher.publishEvent(
          new VideoCopyOutputMismatchEvent(streamSessionId, jobAttemptId, variantLabel));
      return;
    }

    if (WorkerConnection.isCopyDolbyVisionConversionFailure(job, failed)) {
      eventPublisher.publishEvent(
          new DolbyVisionConversionFailedEvent(streamSessionId, jobAttemptId, variantLabel));
      return;
    }

    if (failed.getFailure() == JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES) {
      eventPublisher.publishEvent(
          CopiedStreamsWithoutSamplesEvent.builder()
              .streamSessionId(streamSessionId)
              .jobAttemptId(jobAttemptId)
              .variantLabel(variantLabel)
              .streamIndexes(WorkerConnection.namedStreamsWithoutSamples(failed))
              .namesCopiedVideoOrMultiplexedTrack(
                  WorkerConnection.namesCopiedVideoOrMultiplexedTrack(job, failed))
              .build());
      return;
    }

    eventPublisher.publishEvent(
        TerminalTranscodeFailureEvent.builder()
            .streamSessionId(streamSessionId)
            .jobAttemptId(jobAttemptId)
            .variantLabel(variantLabel)
            .failure(failure.get())
            .build());
  }

  private synchronized ReportedJobAttemptEnd acceptJobAttemptFailure(
      UUID workerId, UUID workerSessionId, JobAttemptFailed failed) {
    return currentConnection(workerId, workerSessionId)
        .map(connection -> connection.failJobAttempt(failed))
        .orElseGet(ReportedJobAttemptEnd.Unknown::new);
  }

  Optional<VariantJob> releaseJobAttempt(UUID workerId, UUID workerSessionId, UUID jobAttemptId) {
    return currentConnection(workerId, workerSessionId)
        .flatMap(connection -> connection.releaseJobAttempt(jobAttemptId));
  }

  /** How a worker's report that a job attempt ended matched the server's state. */
  sealed interface ReportedJobAttemptEnd {
    /** The worker's session ran the job attempt, which the report ends. */
    record Released(VariantJob job) implements ReportedJobAttemptEnd {}

    /** The server had stopped the job attempt and was waiting for the worker to report its end. */
    record StoppedByServer() implements ReportedJobAttemptEnd {}

    /** The worker's current session neither ran the job attempt nor was told to stop it. */
    record Unknown() implements ReportedJobAttemptEnd {}
  }

  /**
   * Ends the job attempt a worker reports completed or stopped. A report for an attempt the server
   * told to stop is expected, and a failure report can stand in for it ({@link #failJobAttempt});
   * any other report for an attempt the session does not run counts as unknown.
   */
  ReportedJobAttemptEnd endReportedJobAttempt(
      UUID workerId, UUID workerSessionId, UUID jobAttemptId) {
    var end =
        currentConnection(workerId, workerSessionId)
            .map(connection -> connection.endReportedJobAttempt(jobAttemptId))
            .orElseGet(ReportedJobAttemptEnd.Unknown::new);
    countIfUnknown(end);
    return end;
  }

  /**
   * Ends the job attempt that a worker reports completed, after publishing its completion. A held
   * request that the end wakes therefore finds what the completion showed, such as a copy that ran
   * short (ADR 0052).
   */
  ReportedJobAttemptEnd completeReportedJobAttempt(
      UUID workerId, UUID workerSessionId, JobAttemptCompleted completed) {
    var jobAttemptId = fromProto(completed.getJobAttemptId());
    var completedJob =
        currentConnection(workerId, workerSessionId)
            .flatMap(connection -> connection.activeJob(jobAttemptId));
    completedJob.ifPresent(job -> publishCompletion(job, completed));
    var end = endReportedJobAttempt(workerId, workerSessionId, jobAttemptId);
    // A seek can stop the job attempt while its completion is published, so its end wakes no
    // request; the completion still answers held audio rendition requests (ADR 0043).
    completedJob.ifPresent(
        job -> heldRequests.wakeAudioRenditions(fromProto(job.getStreamSessionId())));
    return end;
  }

  /**
   * Publishes a running job attempt's progress, which the worker sends only when a value of the
   * report has grown: the output's end, or the bytes read where the output cannot grow. A report
   * for an attempt that the current session does not run is ignored.
   */
  void reportProgress(UUID workerId, UUID workerSessionId, JobAttemptProgress progress) {
    currentConnection(workerId, workerSessionId)
        .flatMap(connection -> connection.activeJob(fromProto(progress.getJobAttemptId())))
        .ifPresent(
            job ->
                publishProgress(
                    job.getStreamSessionId(),
                    job.getJobAttemptId(),
                    job.getVariant().getVariantLabel()));
  }

  /** ADR 0037: data accepted for an authorized media segment upload is job attempt progress. */
  void reportUploadProgress(UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    if (!authorizesUpload(authenticatedWorkerId, metadata)) {
      return;
    }

    // A rendition's segment is no output of the variant, so it reports no progress of the
    // variant and wakes no request held on the variant (#1025).
    if (metadata.hasAudioRenditionSegment()) {
      return;
    }

    publishProgress(
        metadata.getStreamSessionId(), metadata.getJobAttemptId(), metadata.getVariantLabel());
  }

  /** An ended upload's temporary file could not be deleted, so it stays in the segment folder. */
  void countUploadDiscardFailure() {
    containedFailures.countSegmentUploadDiscardFailure();
  }

  // A held request's pass re-measures its stall deadline and counts as an access of the stream
  // session, so progress on a long merged segment wakes the requests held on the variant. The
  // synchronous event restarts the stall clock first, so a woken pass never sees the old deadline.
  private void publishProgress(Uuid streamSessionId, Uuid jobAttemptId, String variantLabel) {
    eventPublisher.publishEvent(
        JobAttemptProgressedEvent.builder()
            .streamSessionId(fromProto(streamSessionId))
            .jobAttemptId(fromProto(jobAttemptId))
            .variantLabel(variantLabel)
            .build());
    heldRequests.wakeVariant(fromProto(streamSessionId), variantLabel);
  }

  private void publishMediaSegment(WorkerConnection connection, SegmentUploadMetadata metadata) {
    var index = SegmentNames.indexOf(metadata.getSegmentName());
    if (index.isEmpty()) {
      return;
    }

    eventPublisher.publishEvent(
        MediaSegmentPublishedEvent.builder()
            .streamSessionId(fromProto(metadata.getStreamSessionId()))
            .jobAttemptId(fromProto(metadata.getJobAttemptId()))
            .variantLabel(metadata.getVariantLabel())
            .segmentIndex(index.getAsInt())
            .executionTarget(connection.executionTargetId())
            .build());
  }

  private void publishCompletion(VariantJob job, JobAttemptCompleted completed) {
    eventPublisher.publishEvent(
        JobAttemptCompletedEvent.builder()
            .streamSessionId(fromProto(job.getStreamSessionId()))
            .jobAttemptId(fromProto(job.getJobAttemptId()))
            .variantLabel(job.getVariant().getVariantLabel())
            .startSequenceNumber(job.getExecution().getStartSequenceNumber())
            .sourceEndedEarly(sourceEndedEarly(completed))
            .streamEnds(streamEnds(completed))
            .build());
  }

  // A stream end is a well-formed, non-negative protobuf duration; the server ignores any other.
  private static List<SourceStreamEnd> streamEnds(JobAttemptCompleted completed) {
    return completed.getStreamEndsList().stream()
        .filter(end -> end.hasStreamIndex() && end.hasEndTime())
        .filter(end -> end.getEndTime().getSeconds() >= 0)
        .filter(
            end -> end.getEndTime().getNanos() >= 0 && end.getEndTime().getNanos() < 1_000_000_000)
        .map(
            end ->
                new SourceStreamEnd(
                    end.getStreamIndex(),
                    Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos())))
        .toList();
  }

  // The worker always names the last segment with source media in its report.
  private static Optional<SourceEndedEarly> sourceEndedEarly(JobAttemptCompleted completed) {
    if (!completed.hasSourceEndedEarly()) {
      return Optional.empty();
    }

    var report = completed.getSourceEndedEarly();
    return Optional.of(
        new SourceEndedEarly(
            report.getLastSegmentWithSourceMedia(),
            report.getStreamIndexesWithMediaAfterLastSegmentList()));
  }

  private void countIfUnknown(ReportedJobAttemptEnd end) {
    if (end instanceof ReportedJobAttemptEnd.Unknown) {
      unknownJobAttemptReports.increment();
    }
  }

  void checkReportedEncoderBackend(UUID workerId, UUID workerSessionId, JobAttemptStarted started) {
    currentConnection(workerId, workerSessionId)
        .ifPresent(connection -> followUpStartReport(workerId, connection, started));
  }

  private void followUpStartReport(
      UUID workerId, WorkerConnection connection, JobAttemptStarted started) {
    switch (connection.checkReportedEncoderBackend(started)) {
      case StartReportFollowUp.None _ -> {
        // The attempt runs its pinned encoder, or no encoder was withdrawn.
      }
      case StartReportFollowUp.WarnOfMissingEncoders _ ->
          warnIfMissingEncoders(workerId, connection);
      case StartReportFollowUp.PublishHardwareEncoderFailure(var job) ->
          publishHardwareEncoderFailedEvent(job);
    }
  }

  private sealed interface StartReportFollowUp {
    record None() implements StartReportFollowUp {}

    record WarnOfMissingEncoders() implements StartReportFollowUp {}

    record PublishHardwareEncoderFailure(VariantJob job) implements StartReportFollowUp {}
  }

  private Optional<WorkerConnection> currentConnection(UUID workerId, UUID workerSessionId) {
    return Optional.ofNullable(connections.get(workerId))
        .filter(connection -> connection.workerSessionId().equals(workerSessionId));
  }

  boolean authorizesUpload(UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    var connection = connections.get(authenticatedWorkerId);
    return connection != null && connection.authorizesUpload(metadata);
  }

  // One upload's publication outcome with the start of the job attempt it was authorized
  // against, which an audio rendition's announcement names (#503).
  private record AuthorizedPublication(SegmentPublication publication, int startSequenceNumber) {

    private boolean isPublished() {
      return publication == SegmentPublication.PUBLISHED;
    }
  }

  /** Empty when the upload no longer belongs to an active job attempt of this connection. */
  Optional<SegmentPublication> publishIfAuthorized(
      UUID authenticatedWorkerId,
      SegmentUploadMetadata metadata,
      Supplier<SegmentPublication> publish) {
    // Unsynchronized on purpose: a segment publish renames a file, or reads and compares an
    // initialization segment, and must not queue behind worker register/disconnect. Stale lookups
    // fail the connection's re-check.
    var connection = connections.get(authenticatedWorkerId);
    if (connection == null || !connection.awaitConfirmedEncoderBackend(metadata)) {
      return Optional.empty();
    }

    var outcome = connection.publishIfStillAuthorized(metadata, publish);
    if (metadata.hasAudioRenditionSegment()) {
      announceRenditionSegmentStored(outcome, metadata);
      return outcome.map(AuthorizedPublication::publication);
    }

    // Credited before the wake, so that a woken request finds the segment counted as the job
    // attempt's output.
    var published = outcome.filter(AuthorizedPublication::isPublished);
    published.ifPresent(_ -> publishMediaSegment(connection, metadata));
    outcome.ifPresent(
        _ ->
            heldRequests.wakeVariant(
                fromProto(metadata.getStreamSessionId()), metadata.getVariantLabel()));
    published.ifPresent(
        _ -> capacityMeters.segmentPublished(authenticatedWorkerId, connection, metadata));
    published
        .filter(_ -> SegmentNames.indexOf(metadata.getSegmentName()).isPresent())
        .ifPresent(
            _ ->
                eventPublisher.publishEvent(
                    new MediaSegmentStoredEvent(
                        fromProto(metadata.getStreamSessionId()),
                        SegmentNames.storedSegmentName(
                            metadata.getVariantLabel(), metadata.getSegmentName()))));
    return outcome.map(AuthorizedPublication::publication);
  }

  // A rendition's segment is no output of the variant, so it wakes no request held on the
  // variant and credits no production speed; it announces the store and wakes the rendition's
  // holders (#1025).
  private void announceRenditionSegmentStored(
      Optional<AuthorizedPublication> outcome, SegmentUploadMetadata metadata) {
    var published = outcome.filter(AuthorizedPublication::isPublished);
    if (published.isEmpty()) {
      return;
    }

    var streamSessionId = fromProto(metadata.getStreamSessionId());
    var streamIndex = metadata.getAudioRenditionSegment().getStreamIndex();
    eventPublisher.publishEvent(
        AudioRenditionSegmentStoredEvent.builder()
            .streamSessionId(streamSessionId)
            .jobAttemptId(fromProto(metadata.getJobAttemptId()))
            .startSequenceNumber(published.get().startSequenceNumber())
            .streamIndex(streamIndex)
            .segmentName(metadata.getSegmentName())
            .build());
    heldRequests.wakeAudioRendition(streamSessionId, streamIndex);
  }

  // The store keeps a rendition's segment under its stream index and a variant's under the
  // variant's label (#1025).
  static String storedSegmentName(SegmentUploadMetadata metadata) {
    if (metadata.hasAudioRenditionSegment()) {
      return SegmentNames.storedAudioRenditionSegmentName(
          metadata.getAudioRenditionSegment().getStreamIndex(), metadata.getSegmentName());
    }

    return SegmentNames.storedSegmentName(metadata.getVariantLabel(), metadata.getSegmentName());
  }

  private final class WorkerConnection implements WorkerCapacityMeters.Session {

    private final UUID workerSessionId;
    private final WorkerIdentity worker;
    private final Set<Uuid> sourceNamespaceIds;
    private final Set<Integer> probeVersions;
    private final Set<Integer> measurementVersions;
    private final Set<Integer> bitstreamRewrites;
    private final Set<Integer> videoCopyFeatures;
    // What the worker's burn-in of each image subtitle format adds to every one of its encoders.
    private final Set<VideoEncodeFeature> burnInFeatures;
    private final Set<Integer> audioFeatures;
    // The worker-verified encoder that counts for each codec family, keyed by family name. A start
    // report that names another backend withdraws the family's entry for this worker session.
    private final Map<String, WorkerVerifiedEncoder> countedEncoders;
    // The software encoder of each codec family, which a software encode after a hardware encoder
    // failure runs, keyed by family name (ADR 0044).
    private final Map<String, WorkerVerifiedEncoder> softwareEncoders;
    // The codec families whose hardware encoder failed on this worker session and that the worker
    // has not offered in hardware again since.
    private final Set<String> hardwareFailedFamilies = ConcurrentHashMap.newKeySet();
    private final int maximumActiveVariants;
    // A worker may report new background and keyframe packet scan capacities at any time during
    // its session.
    private final AtomicReference<GrantedProbeCapacities> grantedProbeCapacities;
    private final StreamObserver<EstablishWorkerSessionResponse> responseObserver;
    // Guards the response observer, which gRPC does not make thread safe. A command that reads no
    // connection state takes only this lock, so it never waits for a publication that holds the
    // connection's monitor through its file I/O. Taken after the monitor, never before it.
    private final Object outbound = new Object();

    private final Map<UUID, VariantJob> activeVariants = new ConcurrentHashMap<>();
    // Each active encode, keyed by job attempt id, with the encoder it was dispatched for. Its
    // start report must name that encoder's backend before any of its uploads publishes.
    private final Map<UUID, EncodeAttempt> encodeAttempts = new ConcurrentHashMap<>();
    private final Map<UUID, PendingProbe> activeProbes = new ConcurrentHashMap<>();
    // The job attempts that this server stopped and whose end the worker has not reported yet.
    private final Set<UUID> stoppedJobAttempts = ConcurrentHashMap.newKeySet();

    private WorkerConnection(
        UUID workerSessionId,
        WorkerRegistration registration,
        StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
      this.workerSessionId = workerSessionId;
      worker = registration.getWorker();
      sourceNamespaceIds = Set.copyOf(registration.getCapabilities().getSourceNamespaceIdsList());
      probeVersions = Set.copyOf(registration.getCapabilities().getProbeVersionsList());
      measurementVersions = Set.copyOf(registration.getCapabilities().getMeasurementVersionsList());
      bitstreamRewrites =
          Set.copyOf(registration.getCapabilities().getBitstreamRewritesValueList());
      videoCopyFeatures =
          Set.copyOf(registration.getCapabilities().getVideoCopyFeaturesValueList());
      burnInFeatures =
          registration.getCapabilities().getBurnInSubtitleFormatsList().stream()
              .map(RemoteImageSubtitleFormatMapper::fromProto)
              .flatMap(Optional::stream)
              .map(ImageSubtitleFormat::burnInFeature)
              .collect(Collectors.toUnmodifiableSet());
      audioFeatures = Set.copyOf(registration.getCapabilities().getAudioFeaturesValueList());
      countedEncoders =
          new ConcurrentHashMap<>(
              byCodecFamily(
                  registration.getCapabilities().getVideoEncodersList(),
                  LiveWorkerConnectionRegistry::isCountedForEncodes));
      softwareEncoders =
          byCodecFamily(
              registration.getCapabilities().getSoftwareVideoEncodersList(),
              encoder -> encoder.backend().kind() == EncoderBackend.Kind.SOFTWARE);
      maximumActiveVariants = registration.getAvailableSlots();
      grantedProbeCapacities = new AtomicReference<>(GrantedProbeCapacities.of(registration));
      this.responseObserver = responseObserver;
    }

    private UUID workerSessionId() {
      return workerSessionId;
    }

    private Map<String, WorkerVerifiedEncoder> byCodecFamily(
        List<WorkerVerifiedVideoEncoder> encoders, Predicate<WorkerVerifiedEncoder> kept) {
      return encoders.stream()
          .map(RemoteEncoderBackendMapper::workerVerifiedEncoder)
          .flatMap(Optional::stream)
          .filter(kept)
          .map(encoder -> encoder.withWorkerFeatures(burnInFeatures))
          .collect(
              Collectors.toUnmodifiableMap(
                  encoder -> encoder.backend().codecFamily(), Function.identity()));
    }

    private synchronized boolean replaceVideoEncoders(List<WorkerVerifiedVideoEncoder> encoders) {
      var replacement = byCodecFamily(encoders, LiveWorkerConnectionRegistry::isCountedForEncodes);
      // Readers outside this lock see each family's entry replaced in place, never an empty map.
      countedEncoders.keySet().retainAll(replacement.keySet());
      countedEncoders.putAll(replacement);
      hardwareFailedFamilies.removeIf(
          family ->
              Optional.ofNullable(replacement.get(family))
                  .filter(encoder -> encoder.backend().kind() == EncoderBackend.Kind.HARDWARE)
                  .isPresent());
      return true;
    }

    private ExecutionTargetId executionTargetId() {
      return new ExecutionTargetId(workerSessionId.toString());
    }

    // A subtitle extraction start takes only the outbound lock, so the session's capacity is
    // offered under that lock: a start that it admits reaches the worker after the acceptance.
    private synchronized void accept(WorkerRegistration registration) {
      var accepted =
          WorkerSessionAccepted.newBuilder()
              .setWorkerSessionId(toProto(workerSessionId))
              .setSegmentUploadLimit(SegmentUploadLimits.MAXIMUM_SEGMENT_UPLOADS_PER_WORKER)
              .setProbeReportLimit(ProbeReportLimits.REPORT_CALLS_PER_WORKER)
              .setProbeReportLengthLimitBytes(probeReportLimits.lengthLimitBytes())
              .setKeyframeLimit(probeReportLimits.keyframeLimit())
              .setMeasuredKeyframeIntervalLimit(probeReportLimits.measuredKeyframeIntervalLimit())
              .setProbeResultLengthLimitBytes(probeReportLimits.resultLengthLimitBytes())
              .setSubtitleDocumentLengthLimitBytes(subtitleReportLimits.documentLengthLimitBytes())
              .setSubtitleAssDocumentLengthLimitBytes(
                  subtitleReportLimits.assDocumentLengthLimitBytes())
              .setSubtitlePgsDocumentLengthLimitBytes(
                  subtitleReportLimits.pgsDocumentLengthLimitBytes())
              .setSubtitleFontLengthLimitBytes(subtitleReportLimits.fontLengthLimitBytes())
              .setSubtitleExtractionTrackLimit(SubtitleReportLimits.TRACK_LIMIT)
              .setSubtitleReportDataLengthLimitBytes(SubtitleReportLimits.DATA_LENGTH_LIMIT_BYTES)
              .setSubtitleFontFileNameLengthLimitBytes(
                  SubtitleReportLimits.FONT_FILE_NAME_LENGTH_LIMIT_BYTES)
              .setSubtitleFontMediaTypeLengthLimitBytes(
                  SubtitleReportLimits.FONT_MEDIA_TYPE_LENGTH_LIMIT_BYTES);
      synchronized (outbound) {
        subtitleExtractions.connect(workerSessionId, registration, this::trySend);
        responseObserver.onNext(
            EstablishWorkerSessionResponse.newBuilder().setSessionAccepted(accepted).build());
      }
    }

    // The encoder is chosen under this monitor, so an encoder change cannot come between the
    // choice and the start command.
    private synchronized Optional<VariantDispatch> tryDispatch(
        VariantJob job, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
      var dispatch = dispatchFor(job.getDecision(), pinnedEncoder);
      if (dispatch.isEmpty()
          || terminalFailures.containsKey(fromProto(job.getStreamSessionId()))
          || !canAccessSource(job)
          || !canDeliverAudio(job.getDecision())
          || !canDeliverVideoAsPlanned(job.getDecision().getVideo())
          || (!copiesVideo(job) && availableSlots() == 0)) {
        return Optional.empty();
      }

      var sent = withSoftwareEncoderFlag(job, dispatch.get().encoder());
      var command = StartVariantCommand.newBuilder().setTarget(worker).setJob(sent).build();
      if (!trySend(EstablishWorkerSessionResponse.newBuilder().setStartVariant(command).build())) {
        return Optional.empty();
      }
      var jobAttemptId = fromProto(sent.getJobAttemptId());
      activeVariants.put(jobAttemptId, sent);
      dispatch
          .get()
          .encoder()
          .ifPresent(
              encoder ->
                  encodeAttempts.put(
                      jobAttemptId, new EncodeAttempt(encoder, new CompletableFuture<>())));
      return dispatch;
    }

    // Empty when the job encodes video on an encoder that this worker does not run, or on one that
    // does not list every feature that the planned output needs.
    private Optional<VariantDispatch> dispatchFor(
        TranscodeDecision decision, Optional<WorkerVerifiedEncoder> pinnedEncoder) {
      if (!encodesVideo(decision)) {
        return Optional.of(new VariantDispatch(Optional.empty()));
      }

      var encoder =
          pinnedEncoder.isPresent()
              ? pinnedEncoder.filter(
                  pinned -> runsPinnedEncoderWritingThePlannedOutput(pinned, decision))
              : encoderFor(decision).filter(chosen -> writesThePlannedOutput(chosen, decision));
      return encoder.map(chosen -> new VariantDispatch(Optional.of(chosen)));
    }

    // A job on a software encoder asks for it even where the worker counts it: the worker may offer
    // its hardware encoder again before it reads the job, and would then run that instead.
    private static VariantJob withSoftwareEncoderFlag(
        VariantJob job, Optional<WorkerVerifiedEncoder> encoder) {
      var software =
          encoder.filter(chosen -> chosen.backend().kind() == EncoderBackend.Kind.SOFTWARE);
      if (software.isEmpty() || job.getDecision().getVideo().getSoftwareEncoder()) {
        return job;
      }

      var flagged = job.toBuilder();
      flagged.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true);
      return flagged.build();
    }

    private synchronized ProbeDispatch tryDispatchProbe(ProbeRequest request) {
      if (!canRunProbes(request.getSource().getSourceNamespaceId(), request.getProbeVersion())
          || !canRunBitrateScanChunk(request)) {
        return new ProbeDispatch.Refused(ProbeRefusal.NO_COMPATIBLE_WORKER);
      }

      if (!grantedProbeCapacities.get().fits(ProbeKind.of(request), runningProbeKinds())) {
        return new ProbeDispatch.Refused(ProbeRefusal.WORKERS_BUSY);
      }

      var attemptId = fromProto(request.getProbeAttemptId());
      var pending = new PendingProbe(request);
      if (pendingProbes.putIfAbsent(attemptId, pending.result()) != null) {
        return new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS);
      }

      activeProbes.put(attemptId, pending);
      pending
          .result()
          .whenComplete(
              (_, failure) -> {
                if (pending.result().isCancelled()) {
                  cancelProbeIfRequested(pending, reasonForCancelledProbe());
                  return;
                }

                if (failure instanceof TimeoutException) {
                  // Never run transport callbacks on CompletableFuture's shared timeout thread.
                  PROBE_DEADLINE_CALLBACKS.execute(
                      () ->
                          cancelProbeIfRequested(
                              pending, ProbeCancelReason.PROBE_CANCEL_REASON_TIMEOUT));
                }
              });
      var command = StartProbeCommand.newBuilder().setTarget(worker).setRequest(request).build();
      if (!trySend(EstablishWorkerSessionResponse.newBuilder().setStartProbe(command).build())) {
        activeProbes.remove(attemptId, pending);
        pendingProbes.remove(attemptId, pending.result());
        return new ProbeDispatch.Refused(ProbeRefusal.WORKER_UNREACHABLE);
      }

      pending.timeOutUnlessEndedOnWorkerWithin(timeoutNanos(request));
      return new ProbeDispatch.Dispatched(pending.result());
    }

    private long timeoutNanos(ProbeRequest request) {
      if (request.getScanKeyframePackets()) {
        return keyframeScanTimeoutNanos;
      }

      if (request.hasBitrateScanChunk()) {
        return bitrateScanChunkTimeoutNanos;
      }

      return probeTimeoutNanos;
    }

    private ProbeCancelReason reasonForCancelledProbe() {
      if (shuttingDown) {
        return ProbeCancelReason.PROBE_CANCEL_REASON_SERVER_SHUTDOWN;
      }

      return ProbeCancelReason.PROBE_CANCEL_REASON_OTHER;
    }

    private void cancelProbeIfRequested(PendingProbe pending, ProbeCancelReason reason) {
      // Publication may hold the connection monitor. The recovery deadline must not wait for it.
      pending
          .terminated()
          .orTimeout(probeCancellationTimeoutNanos, TimeUnit.NANOSECONDS)
          .exceptionally(
              failure -> {
                PROBE_DEADLINE_CALLBACKS.execute(() -> fenceUnresponsiveProbe(pending));
                return null;
              });
      synchronized (this) {
        var attemptId = fromProto(pending.request().getProbeAttemptId());
        if (activeProbes.get(attemptId) != pending) {
          return;
        }

        var command =
            CancelProbeCommand.newBuilder()
                .setTarget(worker)
                .setProbeAttemptId(pending.request().getProbeAttemptId())
                .setReason(reason)
                .build();
        trySend(EstablishWorkerSessionResponse.newBuilder().setCancelProbe(command).build());
      }
    }

    private void fenceUnresponsiveProbe(PendingProbe pending) {
      var attemptId = fromProto(pending.request().getProbeAttemptId());
      if (!activeProbes.remove(attemptId, pending)) {
        return;
      }

      pendingProbes.remove(attemptId, pending.result());
      pending.endReportCall(WORKER_SESSION_ENDED);
      var workerId = fromProto(worker.getWorkerId());
      if (!connections.remove(workerId, this)) {
        return;
      }

      capacityMeters.disconnected(workerId, this);

      log.warn("Worker session {} ignored cancellation of probe {}", workerSessionId, attemptId);
      abandonAllJobsWithoutWaiting()
          .forEach(job -> logAbandonedJob(job, "probe cancellation timed out"));
      synchronized (this) {
        synchronized (outbound) {
          try {
            responseObserver.onError(
                Status.DEADLINE_EXCEEDED
                    .withDescription("Worker did not stop a cancelled probe")
                    .asRuntimeException());
          } catch (RuntimeException failure) {
            log.debug(
                "Worker session {} already closed after probe timeout", workerSessionId, failure);
          }
        }
      }
    }

    private void abandonProbe(UUID attemptId) {
      failProbe(attemptId, "Worker disconnected during probe dispatch", WORKER_SESSION_ENDED);
    }

    // Removing the attempt decides that it has not ended and claims its end in one step, as every
    // other end of a probe attempt does. Takes no monitor: a publication holds the monitor through
    // its file I/O, and the wait that follows a cancel command must not outlast the publication.
    private boolean endProbeWithoutReport(UUID attemptId) {
      return failProbe(
          attemptId, "Worker ended the probe attempt without a probe report", ENDED_WITHOUT_REPORT);
    }

    private boolean failProbe(UUID attemptId, String reason, Status reportCallEnd) {
      var pending = activeProbes.remove(attemptId);
      if (pending == null) {
        return false;
      }

      pending.failForRetry(reason);
      pendingProbes.remove(attemptId, pending.result());
      pending.endReportCall(reportCallEnd);
      return true;
    }

    private ProbeReportAdmission admitProbeReport(UUID attemptId, Consumer<Status> endReportCall) {
      var pending = activeProbes.get(attemptId);
      if (pending == null) {
        return new ProbeReportAdmission.NotOwned();
      }

      if (!pending.tryStartReportCall(endReportCall)) {
        return new ProbeReportAdmission.AlreadyReported();
      }

      // A worker session that ended since the lookup has failed the attempt and found no report
      // call to end.
      if (activeProbes.get(attemptId) != pending) {
        return new ProbeReportAdmission.NotOwned();
      }

      // Stops the probe's timeout and the wait that follows a cancel command.
      pending.endOnWorker();
      return new ProbeReportAdmission.Admitted(new ReportedAttempt(attemptId, pending));
    }

    /** The probe attempt of this worker session that a report call reports. */
    @RequiredArgsConstructor
    private final class ReportedAttempt implements ReportedProbeAttempt {

      private final UUID attemptId;
      private final PendingProbe pending;

      @Override
      public ProbeRequest request() {
        return pending.request();
      }

      @Override
      public boolean complete(ProbeAttemptReport report) {
        return end(
            () -> {
              pending.complete(report);
              countIfNoFreeCapacity(report.getResult());
            });
      }

      @Override
      public void failForAnotherVersion(ProbeAttemptResult reported) {
        end(() -> pending.failForAnotherVersion(reported));
      }

      @Override
      public void failForContractViolation(String message) {
        end(() -> pending.failForContractViolation(message));
      }

      @Override
      public void failForRetry(String reason) {
        end(() -> pending.failForRetry(reason));
      }

      private boolean end(Runnable ending) {
        if (!activeProbes.remove(attemptId, pending)) {
          return false;
        }

        try {
          ending.run();
        } finally {
          pendingProbes.remove(attemptId, pending.result());
        }

        return true;
      }
    }

    private boolean canAccessSource(VariantJob job) {
      return job.hasSource() && canAccessSourceNamespace(job.getSource().getSourceNamespaceId());
    }

    private boolean canEncode(TranscodeDecision decision) {
      return (!encodesVideo(decision) || encoderWritesThePlannedOutput(decision))
          && canDeliverAudio(decision)
          && canDeliverVideoAsPlanned(decision.getVideo());
    }

    private boolean encoderWritesThePlannedOutput(TranscodeDecision decision) {
      return encoderFor(decision)
          .filter(encoder -> writesThePlannedOutput(encoder, decision))
          .isPresent();
    }

    private static boolean writesThePlannedOutput(
        WorkerVerifiedEncoder encoder, TranscodeDecision decision) {
      return encoder.encodeFeatures().containsAll(RemoteVideoEncodeRequirements.features(decision));
    }

    private Stream<WorkerVerifiedEncoder> countedEncoders() {
      return countedEncoders.values().stream();
    }

    private Stream<WorkerVerifiedEncoder> softwareEncoders() {
      return softwareEncoders.values().stream();
    }

    // A rewrite or copy feature that the server's domain does not name yet, such as the profile 7
    // conversion, is one that no decision needs.
    private WorkerVideoCopySupport videoCopySupport() {
      return WorkerVideoCopySupport.builder()
          .plannedOutput(
              videoCopyFeatures.contains(VideoCopyFeature.VIDEO_COPY_FEATURE_PLANNED_OUTPUT_VALUE))
          .bitstreamRewrites(
              bitstreamRewrites.stream()
                  .map(RemoteBitstreamRewriteMapper::fromProto)
                  .flatMap(Optional::stream)
                  .collect(Collectors.toUnmodifiableSet()))
          .dolbyVisionSampleEntries(
              videoCopyFeatures.stream()
                  .map(RemoteVideoCopyRequirements::dolbyVisionSampleEntry)
                  .flatMap(Optional::stream)
                  .collect(Collectors.toUnmodifiableSet()))
          .build();
    }

    private boolean canDeliverVideoAsPlanned(VideoDecision video) {
      return bitstreamRewrites.containsAll(video.getBitstreamRewritesValueList())
          && videoCopyFeatures.containsAll(RemoteVideoCopyRequirements.features(video));
    }

    // A worker that knows no audio renditions reads a job with renditions as one without an audio
    // mode and refuses it (#1025).
    private boolean canDeliverAudio(TranscodeDecision decision) {
      return (!decision.hasAudioRenditions() || deliversAudioRenditions())
          && canEncodeAudioLayout(decision);
    }

    private boolean deliversAudioRenditions() {
      return audioFeatures.contains(AudioFeature.AUDIO_FEATURE_RENDITIONS_VALUE);
    }

    private boolean canEncodeAudioLayout(TranscodeDecision decision) {
      return !RemoteAudioChannelLayouts.needsLayoutEncodingWorker(decision)
          || probeVersions.stream()
              .anyMatch(
                  version ->
                      Integer.compareUnsigned(version, ProbeVersion.FIRST_TO_ENCODE_NAMED_LAYOUTS)
                          >= 0);
    }

    private Optional<WorkerVerifiedEncoder> encoderFor(TranscodeDecision decision) {
      var encoders = decision.getVideo().getSoftwareEncoder() ? softwareEncoders : countedEncoders;
      return RemoteEncoderBackendMapper.videoCodecFamilyName(decision.getVideo().getCodecFamily())
          .map(encoders::get);
    }

    private boolean comesFirstFor(TranscodeDecision decision) {
      if (!decision.getVideo().getSoftwareEncoder()) {
        return encodesInHardware(decision);
      }

      return RemoteEncoderBackendMapper.videoCodecFamilyName(decision.getVideo().getCodecFamily())
          .filter(hardwareFailedFamilies::contains)
          .isPresent();
    }

    private boolean encodesInHardware(TranscodeDecision decision) {
      return encodesVideo(decision)
          && encoderFor(decision)
              .filter(encoder -> encoder.backend().kind() == EncoderBackend.Kind.HARDWARE)
              .isPresent();
    }

    private boolean runsPinnedEncoder(Optional<WorkerVerifiedEncoder> pinnedEncoder) {
      return pinnedEncoder.map(this::runsEncoder).orElse(true);
    }

    // The keyframe-verified flag must match too, as EXT-X-INDEPENDENT-SEGMENTS for the pin needs
    // closed GOPs from every attempt; dispatch checks the encode features. A software pin keeps the
    // software encoder once hardware returns, as every worker runs it (ADR 0100).
    private Optional<WorkerVerifiedEncoder> advertisedEncoder(WorkerVerifiedEncoder pinnedEncoder) {
      var family = pinnedEncoder.backend().codecFamily();
      return Stream.of(countedEncoders.get(family), softwareEncoders.get(family))
          .filter(Objects::nonNull)
          .filter(encoder -> encoder.backend().equals(pinnedEncoder.backend()))
          .filter(encoder -> encoder.keyframeVerified() == pinnedEncoder.keyframeVerified())
          .findFirst();
    }

    private boolean runsEncoder(WorkerVerifiedEncoder pinnedEncoder) {
      return advertisedEncoder(pinnedEncoder).isPresent();
    }

    private boolean runsPinnedEncoderWritingThePlannedOutput(
        WorkerVerifiedEncoder pinnedEncoder, TranscodeDecision decision) {
      return advertisedEncoder(pinnedEncoder)
          .filter(encoder -> writesThePlannedOutput(encoder, decision))
          .isPresent();
    }

    private boolean canEncodeOnPinnedEncoder(
        TranscodeDecision decision, WorkerVerifiedEncoder pinnedEncoder) {
      return runsPinnedEncoderWritingThePlannedOutput(pinnedEncoder, decision)
          && canDeliverAudio(decision)
          && canDeliverVideoAsPlanned(decision.getVideo());
    }

    private boolean canAccessSourceNamespace(Uuid sourceNamespaceId) {
      return sourceNamespaceIds.contains(sourceNamespaceId);
    }

    private synchronized boolean tryStop(UUID jobAttemptId) {
      forgetEncodeAttempt(jobAttemptId);
      var stopped = activeVariants.remove(jobAttemptId);
      if (stopped == null) {
        return false;
      }

      stoppedJobAttempts.add(jobAttemptId);
      wakeHeldRequests(stopped);

      var command =
          StopVariantCommand.newBuilder()
              .setTarget(worker)
              .setJobAttemptId(toProto(jobAttemptId))
              .build();
      trySend(EstablishWorkerSessionResponse.newBuilder().setStopVariant(command).build());
      return true;
    }

    private synchronized boolean stopVariant(UUID streamSessionId, String variantLabel) {
      return activeVariants.entrySet().stream()
          .filter(
              entry ->
                  fromProto(entry.getValue().getStreamSessionId()).equals(streamSessionId)
                      && entry.getValue().getVariant().getVariantLabel().equals(variantLabel))
          .map(Map.Entry::getKey)
          .findFirst()
          .map(this::tryStop)
          .orElse(false);
    }

    /** A send can fail when the worker call died but its disconnect has not been reaped yet. */
    private boolean trySend(EstablishWorkerSessionResponse response) {
      synchronized (outbound) {
        try {
          responseObserver.onNext(response);
          return true;
        } catch (RuntimeException e) {
          log.warn("Failed to send command over worker session {}", workerSessionId, e);
          return false;
        }
      }
    }

    // A worker that failed an attempt before it saw the server's stop reports only the failure.
    // The server stopped that attempt on purpose, so its failure reaches neither the stream
    // session nor the attempt that replaced it.
    private synchronized ReportedJobAttemptEnd failJobAttempt(JobAttemptFailed failed) {
      var attemptId = fromProto(failed.getJobAttemptId());
      var job = activeVariants.get(attemptId);
      if (job != null) {
        terminalFailure(job, failed)
            .ifPresent(
                failure -> terminalFailures.put(fromProto(job.getStreamSessionId()), failure));
        rememberRefusedCopyStart(attemptId, job, failed);
      }

      if (job != null && isHardwareEncoderFailure(job, failed)) {
        markHardwareEncoderFailure(job);
      }

      return endReportedJobAttempt(attemptId);
    }

    // Callers mark the failure before they end the attempt, so a held request that the end wakes
    // already finds it.
    private void markHardwareEncoderFailure(VariantJob job) {
      RemoteEncoderBackendMapper.videoCodecFamilyName(job.getDecision().getVideo().getCodecFamily())
          .ifPresent(hardwareFailedFamilies::add);
      hardwareEncoderFailures
          .computeIfAbsent(fromProto(job.getStreamSessionId()), _ -> ConcurrentHashMap.newKeySet())
          .add(job.getVariant().getVariantLabel());
    }

    // Recorded before the attempt's end wakes the held requests, so a woken request finds it.
    private void rememberRefusedCopyStart(UUID attemptId, VariantJob job, JobAttemptFailed failed) {
      if (failed.getFailure() != JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED
          || !copiesVideo(job)) {
        return;
      }

      refusedCopyStarts.put(
          attemptId,
          new RefusedCopyStart(fromProto(job.getStreamSessionId()), executionTargetId()));
    }

    // A replacement with the same decision repeats an output mismatch on the same backend, an
    // invalid specification anywhere, a Dolby Vision conversion failure, a late first segment on
    // the same read, and a copy's over-cap segment, as copy attempts cut the same segments.
    private static Optional<TranscodeFailure> terminalFailure(
        VariantJob job, JobAttemptFailed failed) {
      return switch (failed.getFailure()) {
        case JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH -> Optional.of(TranscodeFailure.OUTPUT_MISMATCH);
        case JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION ->
            Optional.of(TranscodeFailure.INVALID_SPECIFICATION);
        case JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED ->
            Optional.of(TranscodeFailure.DOLBY_VISION_CONVERSION_FAILED);
        case JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED -> segmentCapFailure(job);
        case JOB_ATTEMPT_FAILURE_FIRST_SEGMENT_OPENED_LATE ->
            Optional.of(TranscodeFailure.FIRST_SEGMENT_OPENED_LATE);
        case JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES ->
            streamsWithoutSamplesFailure(job, failed);
        case JOB_ATTEMPT_FAILURE_UNSPECIFIED,
            JOB_ATTEMPT_FAILURE_SOURCE_UNAVAILABLE,
            JOB_ATTEMPT_FAILURE_STARTUP_FAILED,
            JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED,
            JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED,
            JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED,
            UNRECOGNIZED ->
            Optional.empty();
      };
    }

    // A replacement attempt copies the same packets, so a copied stream without samples fails it
    // the same way; a stream the job encodes is padded, which a replacement attempt can do (ADR
    // 0094).
    private static Optional<TranscodeFailure> streamsWithoutSamplesFailure(
        VariantJob job, JobAttemptFailed failed) {
      if (copiedStreamsWithoutSamples(job, failed).isEmpty()) {
        return Optional.empty();
      }

      return Optional.of(TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES);
    }

    static Set<Integer> copiedStreamsWithoutSamples(VariantJob job, JobAttemptFailed failed) {
      var decision = job.getDecision();
      return namedStreamsWithoutSamples(failed).stream()
          .filter(index -> isCopiedStream(decision, index))
          .collect(Collectors.toUnmodifiableSet());
    }

    // An entry without a stream index names nothing.
    static Set<Integer> namedStreamsWithoutSamples(JobAttemptFailed failed) {
      return failed.getStreamsWithoutSamplesList().stream()
          .filter(SourceStreamWithoutSamples::hasStreamIndex)
          .map(SourceStreamWithoutSamples::getStreamIndex)
          .collect(Collectors.toUnmodifiableSet());
    }

    static boolean namesCopiedVideoOrMultiplexedTrack(VariantJob job, JobAttemptFailed failed) {
      var decision = job.getDecision();
      return namedStreamsWithoutSamples(failed).stream()
          .anyMatch(
              index ->
                  copiesVideoStream(decision, index) || copiesMultiplexedAudio(decision, index));
    }

    private static boolean isCopiedStream(TranscodeDecision decision, int streamIndex) {
      return copiesVideoStream(decision, streamIndex)
          || copiesMultiplexedAudio(decision, streamIndex)
          || copiesAudioRendition(decision, streamIndex);
    }

    private static boolean copiesVideoStream(TranscodeDecision decision, int streamIndex) {
      return decision.hasVideo()
          && decision.getVideo().getMode() == VideoMode.VIDEO_MODE_COPY
          && decision.getVideo().hasStreamIndex()
          && decision.getVideo().getStreamIndex() == streamIndex;
    }

    private static boolean copiesMultiplexedAudio(TranscodeDecision decision, int streamIndex) {
      return decision.hasAudio()
          && decision.getAudio().getMode() == AudioMode.AUDIO_MODE_COPY
          && decision.getAudio().hasStreamIndex()
          && decision.getAudio().getStreamIndex() == streamIndex;
    }

    private static boolean copiesAudioRendition(TranscodeDecision decision, int streamIndex) {
      if (!decision.hasAudioRenditions()) {
        return false;
      }

      return Optional.ofNullable(
              decision.getAudioRenditions().getRenditionsByStreamIndexMap().get(streamIndex))
          .map(rendition -> rendition.getDecision().getMode() == AudioMode.AUDIO_MODE_COPY)
          .orElse(false);
    }

    // Only a stream session that copies the video cuts keyframe-merged segments. An encode runs on
    // the plain grid, which keeps ordinary recovery for a segment over the cap even when its final
    // slot merges into the last segment and the job lists every segment's start (ADR 0037).
    private static Optional<TranscodeFailure> segmentCapFailure(VariantJob job) {
      if (!copiesVideo(job)) {
        return Optional.empty();
      }

      return Optional.of(TranscodeFailure.SEGMENT_CAP_EXCEEDED);
    }

    private static boolean isCopyOutputMismatch(VariantJob job, JobAttemptFailed failed) {
      return failed.getFailure() == JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH
          && copiesVideo(job);
    }

    private static boolean isCopyDolbyVisionConversionFailure(
        VariantJob job, JobAttemptFailed failed) {
      return failed.getFailure()
              == JobAttemptFailure.JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED
          && copiesVideo(job);
    }

    private static boolean copiesVideo(VariantJob job) {
      return LiveWorkerConnectionRegistry.copiesVideo(job.getDecision());
    }

    private Optional<VariantJob> activeJob(UUID jobAttemptId) {
      return Optional.ofNullable(activeVariants.get(jobAttemptId));
    }

    private synchronized ReportedJobAttemptEnd endReportedJobAttempt(UUID jobAttemptId) {
      var released = releaseJobAttempt(jobAttemptId);
      if (released.isPresent()) {
        return new ReportedJobAttemptEnd.Released(released.get());
      }

      if (stoppedJobAttempts.remove(jobAttemptId)) {
        return new ReportedJobAttemptEnd.StoppedByServer();
      }

      return new ReportedJobAttemptEnd.Unknown();
    }

    private synchronized Optional<VariantJob> releaseJobAttempt(UUID jobAttemptId) {
      forgetEncodeAttempt(jobAttemptId);
      var released = Optional.ofNullable(activeVariants.remove(jobAttemptId));
      released.ifPresent(this::wakeHeldRequests);
      return released;
    }

    // Wakes the requests held on the job's variant after the attempt leaves activeVariants, so a
    // woken request finds no running attempt.
    private void wakeHeldRequests(VariantJob job) {
      heldRequests.wakeVariant(
          fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel());
    }

    private synchronized int availableSlots() {
      return Math.max(0, maximumActiveVariants - slotsInUse());
    }

    private int slotsInUse() {
      return (int) activeVariants.values().stream().filter(job -> !copiesVideo(job)).count();
    }

    private boolean canRunProbes(Uuid sourceNamespaceId, int probeVersion) {
      return probeVersions.contains(probeVersion) && canAccessSourceNamespace(sourceNamespaceId);
    }

    private boolean canRunBitrateScanChunk(ProbeRequest request) {
      return !request.hasBitrateScanChunk()
          || measurementVersions.contains(request.getBitrateScanChunk().getMeasurementVersion());
    }

    private List<ProbeKind> runningProbeKinds() {
      return activeProbes.values().stream().map(probe -> ProbeKind.of(probe.request())).toList();
    }

    @Override
    public int playbackSlots() {
      return maximumActiveVariants;
    }

    @Override
    public int playbackSlotsInUse() {
      return slotsInUse();
    }

    @Override
    public int grantedUnits(ProbeKind kind) {
      return grantedProbeCapacities.get().units(kind);
    }

    @Override
    public int runningProbes(ProbeKind kind) {
      return kind.countIn(runningProbeKinds());
    }

    @Override
    public BackgroundProbeCapacityControl backgroundProbeCapacityControl() {
      return grantedProbeCapacities.get().backgroundProbeCapacityControl();
    }

    @Override
    public Set<String> verifiedVideoCodecFamilies() {
      return Set.copyOf(countedEncoders.keySet());
    }

    private synchronized void changeProbeCapacity(ProbeCapacityChanged changed) {
      grantedProbeCapacities.updateAndGet(capacities -> capacities.changedTo(changed));
    }

    private synchronized boolean hasFreePlaybackProbeUnit() {
      return grantedProbeCapacities.get().hasFreePlaybackUnit(runningProbeKinds());
    }

    private synchronized ProbeCapacity probeCapacity() {
      return grantedProbeCapacities.get().capacity(runningProbeKinds());
    }

    private void yieldToSeek(Set<UUID> jobAttemptIds, Duration holdLimit) {
      var command = yieldCommand(jobAttemptIds, holdLimit).setTarget(worker);
      if (trySend(EstablishWorkerSessionResponse.newBuilder().setYieldToSeek(command).build())) {
        yieldCommands.increment();
      }
    }

    private static YieldToSeekCommand.Builder yieldCommand(
        Set<UUID> jobAttemptIds, Duration holdLimit) {
      if (jobAttemptIds.isEmpty()) {
        return YieldToSeekCommand.newBuilder()
            .setResume(ResumePausedJobAttempts.getDefaultInstance());
      }

      var pause =
          PauseJobAttempts.newBuilder()
              .addAllJobAttemptIds(jobAttemptIds.stream().map(ProtoUuid::toProto).toList());
      var schedulableHoldLimit = schedulable(holdLimit);
      pause
          .getHoldLimitBuilder()
          .setSeconds(schedulableHoldLimit.getSeconds())
          .setNanos(schedulableHoldLimit.getNano());
      return YieldToSeekCommand.newBuilder().setPause(pause);
    }

    private void holdBack(Map<UUID, Duration> releaseAfterByJobAttempt) {
      var command = holdBackCommand(releaseAfterByJobAttempt).setTarget(worker);
      if (trySend(EstablishWorkerSessionResponse.newBuilder().setHoldBack(command).build())) {
        holdBackCommands.increment();
      }
    }

    private static HoldBackCommand.Builder holdBackCommand(
        Map<UUID, Duration> releaseAfterByJobAttempt) {
      if (releaseAfterByJobAttempt.isEmpty()) {
        return HoldBackCommand.newBuilder()
            .setRelease(ReleaseHeldBackJobAttempts.getDefaultInstance());
      }

      var hold = HoldBackJobAttempts.newBuilder();
      releaseAfterByJobAttempt.forEach(
          (jobAttemptId, releaseAfter) -> {
            var schedulableReleaseAfter = schedulable(releaseAfter);
            hold.addJobAttemptsBuilder()
                .setJobAttemptId(ProtoUuid.toProto(jobAttemptId))
                .getReleaseAfterBuilder()
                .setSeconds(schedulableReleaseAfter.getSeconds())
                .setNanos(schedulableReleaseAfter.getNano());
          });
      return HoldBackCommand.newBuilder().setHold(hold);
    }

    private static Duration schedulable(Duration delay) {
      return delay.compareTo(LONGEST_WORKER_DELAY) > 0 ? LONGEST_WORKER_DELAY : delay;
    }

    private synchronized void stopStreamSession(UUID streamSessionId) {
      activeVariants.entrySet().stream()
          .filter(entry -> fromProto(entry.getValue().getStreamSessionId()).equals(streamSessionId))
          .map(Map.Entry::getKey)
          .toList()
          .forEach(this::tryStop);
    }

    private synchronized boolean isRunning(UUID streamSessionId, String variantLabel) {
      return activeVariants.values().stream()
          .anyMatch(
              job ->
                  fromProto(job.getStreamSessionId()).equals(streamSessionId)
                      && job.getVariant().getVariantLabel().equals(variantLabel));
    }

    private synchronized boolean authorizesUpload(SegmentUploadMetadata metadata) {
      return authorizedJob(metadata).isPresent();
    }

    // The upload's active job attempt, read under the monitor that authorizes the upload: the job
    // can be removed right after the authorization releases it (#503).
    private synchronized Optional<VariantJob> authorizedJob(SegmentUploadMetadata metadata) {
      if (!isFromThisWorkerSession(metadata)) {
        return Optional.empty();
      }

      var job = activeVariants.get(fromProto(metadata.getJobAttemptId()));
      if (job == null) {
        return Optional.empty();
      }

      if (!jobMatchesUpload(job, metadata) || !namesNoStreamOrOneOfTheJobs(job, metadata)) {
        return Optional.empty();
      }

      return Optional.of(job);
    }

    private boolean isFromThisWorkerSession(SegmentUploadMetadata metadata) {
      return isThisWorkerSession(metadata.getWorkerSessionId(), metadata.getWorker());
    }

    private boolean isThisWorkerSession(Uuid namedSessionId, WorkerIdentity namedWorker) {
      return toProto(workerSessionId).equals(namedSessionId) && worker.equals(namedWorker);
    }

    private boolean jobMatchesUpload(VariantJob job, SegmentUploadMetadata metadata) {
      return job.getStreamSessionId().equals(metadata.getStreamSessionId())
          && job.getJobId().equals(metadata.getJobId())
          && job.getVariant().getVariantLabel().equals(metadata.getVariantLabel());
    }

    // A named stream must be one of the job's audio renditions (#1025). An upload naming none is
    // a variant's, or a rendition's that the metadata check refuses as invalid.
    private static boolean namesNoStreamOrOneOfTheJobs(
        VariantJob job, SegmentUploadMetadata metadata) {
      var rendition = metadata.getAudioRenditionSegment();
      if (!rendition.hasStreamIndex()) {
        return true;
      }

      return job.getDecision()
          .getAudioRenditions()
          .containsRenditionsByStreamIndex(rendition.getStreamIndex());
    }

    private synchronized Optional<AuthorizedPublication> publishIfStillAuthorized(
        SegmentUploadMetadata metadata, Supplier<SegmentPublication> publish) {
      var job = authorizedJob(metadata);
      if (job.isEmpty()) {
        return Optional.empty();
      }

      var outcome = publish.get();
      if (outcome == SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS) {
        refuseDifferingInitialization(metadata);
      }

      return Optional.of(
          new AuthorizedPublication(outcome, job.get().getExecution().getStartSequenceNumber()));
    }

    // Dispatch sends an encode only to a worker that advertises the variant's pinned backend, so
    // the encoder that the attempt was dispatched for is the pin.
    private synchronized StartReportFollowUp checkReportedEncoderBackend(
        JobAttemptStarted started) {
      var jobAttemptId = fromProto(started.getJobAttemptId());
      var job = activeVariants.get(jobAttemptId);
      var attempt = encodeAttempts.get(jobAttemptId);
      if (job == null || attempt == null) {
        return new StartReportFollowUp.None();
      }

      var pinned = attempt.encoder().backend();
      var reported =
          Optional.of(started)
              .filter(JobAttemptStarted::hasEncoderBackend)
              .map(JobAttemptStarted::getEncoderBackend)
              .flatMap(RemoteEncoderBackendMapper::encoderBackend);
      if (reported.equals(Optional.of(pinned))) {
        attempt.backendConfirmed().complete(true);
        return new StartReportFollowUp.None();
      }

      var softwareInPlace = reported.filter(backend -> isSoftwareEncoderInPlaceOf(backend, pinned));
      if (softwareInPlace.isPresent()) {
        // The variant keeps the hardware pin of its first attempt, so it continues in software in
        // a new format attempt rather than on this attempt's output.
        markHardwareEncoderFailure(job);
        tryStop(jobAttemptId);
        log.info(
            "Worker session {} started job attempt {} on {} instead of the withdrawn {}; the"
                + " variant continues in software",
            workerSessionId,
            jobAttemptId,
            softwareInPlace.get().encoder(),
            pinned.encoder());
        return new StartReportFollowUp.PublishHardwareEncoderFailure(job);
      }

      var stopped = tryStop(jobAttemptId);
      // The worker runs another encoder than it advertised, so no later attempt may rely on the
      // advertisement, including a replacement attempt of this variant.
      var withdrawn = countedEncoders.remove(pinned.codecFamily(), attempt.encoder());
      encoderBackendMismatches.increment();
      log.warn(
          "Stopped job attempt {} for stream session {} variant {} because the worker reported"
              + " encoder backend {} instead of the pinned {}; attempt stopped: {}",
          jobAttemptId,
          fromProto(job.getStreamSessionId()),
          job.getVariant().getVariantLabel(),
          reported.map(EncoderBackend::encoder).orElse("none"),
          pinned.encoder(),
          stopped);
      if (!withdrawn) {
        return new StartReportFollowUp.None();
      }

      return new StartReportFollowUp.WarnOfMissingEncoders();
    }

    // A job sent for a hardware encoder carries no software flag, so a worker that withdrew that
    // encoder before it read the job runs it on its software encoder of the family (ADR 0044).
    private boolean isSoftwareEncoderInPlaceOf(EncoderBackend reported, EncoderBackend pinned) {
      return pinned.kind() == EncoderBackend.Kind.HARDWARE
          && Optional.ofNullable(softwareEncoders.get(pinned.codecFamily()))
              .filter(software -> software.backend().equals(reported))
              .isPresent();
    }

    // Unsynchronized: the start report that releases the wait takes this connection's monitor.
    // A copy, or an attempt this connection no longer runs, needs no wait; publication re-checks
    // ownership.
    private boolean awaitConfirmedEncoderBackend(SegmentUploadMetadata metadata) {
      var attempt = encodeAttempts.get(fromProto(metadata.getJobAttemptId()));
      if (attempt == null) {
        return true;
      }

      return attempt
          .backendConfirmed()
          .copy()
          .completeOnTimeout(false, startReportTimeoutNanos, TimeUnit.NANOSECONDS)
          .join();
    }

    private void forgetEncodeAttempt(UUID jobAttemptId) {
      var attempt = encodeAttempts.remove(jobAttemptId);
      if (attempt != null) {
        attempt.backendConfirmed().complete(false);
      }
    }

    private void refuseDifferingInitialization(SegmentUploadMetadata metadata) {
      // Stopping under the monitor that authorized this upload fences the attempt's later uploads.
      // Its initialization segment comes first (ADR 0037), so no media segment of it is published
      // yet; a concurrent disconnect may have ended it.
      var jobAttemptId = fromProto(metadata.getJobAttemptId());
      var stopped = tryStop(jobAttemptId);
      initializationSegmentMismatches.increment();
      log.warn(
          "Refused the initialization segment of job attempt {} for stream session {} because"
              + " it differs from the one stored for {}; attempt stopped: {}",
          jobAttemptId,
          fromProto(metadata.getStreamSessionId()),
          storedSegmentName(metadata),
          stopped);
    }

    /**
     * Takes no connection monitor: a publish holds it across file I/O (a rename, or reading and
     * comparing an initialization segment), and a disconnect must not wait for that. This is also
     * why {@code activeVariants} is a {@code ConcurrentHashMap}.
     */
    private List<VariantJob> abandonAllJobsWithoutWaiting() {
      var drained = List.copyOf(activeVariants.values());
      activeVariants.clear();
      drained.forEach(this::wakeHeldRequests);
      List.copyOf(encodeAttempts.keySet()).forEach(this::forgetEncodeAttempt);
      activeProbes
          .keySet()
          .forEach(attemptId -> failProbe(attemptId, "Worker session ended", WORKER_SESSION_ENDED));
      subtitleExtractions.disconnect(workerSessionId);
      return drained;
    }

    // The monitor orders the replacement after any publication that the old session started.
    private void closeAsReplaced() {
      synchronized (this) {
        synchronized (outbound) {
          try {
            responseObserver.onError(
                Status.ABORTED.withDescription("Worker connection replaced").asRuntimeException());
          } catch (RuntimeException _) {
            // The previous call is already dead; the replacement proceeds regardless.
          }
        }
      }
    }

    private record EncodeAttempt(
        WorkerVerifiedEncoder encoder, CompletableFuture<Boolean> backendConfirmed) {}
  }
}
