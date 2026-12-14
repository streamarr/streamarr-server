package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.transcode.v1.ProbeAttemptReportMetadata;
import com.streamarr.transcode.v1.ProbeCancelReason;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.ProbeRequest;
import io.grpc.Status;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class WorkerProbes {
  private static final Executor PROBE_DEADLINE_CALLBACKS =
      command -> Thread.ofVirtual().name("worker-probe-deadline").start(command);
  private final long probeTimeoutNanos;
  private final long keyframeScanTimeoutNanos;
  private final long bitrateScanChunkTimeoutNanos;
  private final long probeCancellationTimeoutNanos;
  private final ProbeReportLimits probeReportLimits;
  private volatile boolean shuttingDown;
  private final LiveWorkerConnectionRegistry registry;
  private final ProbeAttempts attempts;

  WorkerProbes(
      @NonNull LiveWorkerConnectionRegistry registry,
      @NonNull ProbeAttempts attempts,
      @NonNull WorkerSessionServerConfiguration configuration) {
    this.registry = registry;
    this.attempts = attempts;
    probeTimeoutNanos = configuration.probeTimeout().toNanos();
    keyframeScanTimeoutNanos = configuration.keyframeScanTimeout().toNanos();
    bitrateScanChunkTimeoutNanos = configuration.bitrateScanChunkTimeout().toNanos();
    probeCancellationTimeoutNanos = configuration.probeCancellationTimeout().toNanos();
    probeReportLimits = configuration.probeReportLimits();
  }

  /**
   * Replaces the background probe capacity and keyframe packet scan capacity of the worker's
   * current session. Probes that already run keep running. Returns false, and changes nothing, when
   * the report comes from a session that is no longer current.
   */
  boolean tryChangeProbeCapacity(
      UUID workerId, UUID workerSessionId, ProbeCapacityChanged changed) {
    var connection = registry.currentConnection(workerId, workerSessionId);
    if (connection.isEmpty()) {
      return false;
    }

    connection.orElseThrow().changeProbeCapacity(changed);
    log.debug(
        "Worker {} changed its background probe capacity to {} and its keyframe packet scan"
            + " capacity to {}",
        workerId,
        changed.getBackgroundProbeCapacity(),
        changed.getKeyframePacketScanCapacity());
    return true;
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
      switch (connection.withRegistrationLock(() -> tryDispatchProbe(connection, request))) {
        case ProbeDispatch.Dispatched dispatched when registry.isCurrent(connection) -> {
          return dispatched;
        }
        case ProbeDispatch.Dispatched _ -> {
          connection.probes.abandonProbe(fromProto(attemptId));
          refusal = refusal.mostSpecific(ProbeRefusal.WORKER_UNREACHABLE);
        }
        case ProbeDispatch.Refused(var reason) -> refusal = refusal.mostSpecific(reason);
      }
    }

    attempts.countIfWaitingForWorker(refusal);
    return new ProbeDispatch.Refused(refusal);
  }

  // A playback probe goes first to a worker with a free playback unit, leaving background units to
  // background probes. Each worker's free unit is read once, as probes start and finish
  // concurrently and a sort whose keys change mid-sort may throw.
  private List<WorkerConnection> candidatesFor(ProbeKind kind) {
    var candidates = List.copyOf(registry.all());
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

  /**
   * The probe capacity of the connected workers that run probes of the version in the namespace.
   */
  ProbeCapacity probeCapacity(UUID sourceNamespaceId, int probeVersion) {
    var sourceNamespace = toProto(sourceNamespaceId);
    var capacities =
        registry.all().stream()
            .filter(connection -> connection.canRunProbes(sourceNamespace, probeVersion))
            .map(WorkerConnection::probeCapacity)
            .toList();
    return capacities.stream().reduce(ProbeCapacity.NONE, ProbeCapacity::plus);
  }

  ProbeReportLimits probeReportLimits() {
    return probeReportLimits;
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
    var connection =
        registry.currentConnection(
            authenticatedWorkerId, metadata.getWorkerSessionId(), metadata.getWorker());
    if (connection.isEmpty()) {
      return new ProbeReportAdmission.NotOwned();
    }

    return connection
        .orElseThrow()
        .probes
        .admitProbeReport(fromProto(metadata.getProbeAttemptId()), endReportCall);
  }

  /**
   * Ends a probe attempt a worker reports ended without a probe report, as a lost worker's would: a
   * probe still awaiting its report fails for a retry. Returns false and changes nothing when the
   * reporting session did not start the attempt or it already ended.
   */
  boolean endProbeAttemptWithoutReport(UUID workerId, UUID workerSessionId, UUID probeAttemptId) {
    var connection = registry.currentConnection(workerId, workerSessionId);
    return connection
        .map(worker -> worker.probes.endProbeWithoutReport(probeAttemptId))
        .orElse(false);
  }

  boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    var sourceNamespace = toProto(sourceNamespaceId);
    return registry.all().stream()
        .anyMatch(connection -> connection.canRunProbes(sourceNamespace, probeVersion));
  }

  /** From this call on, a probe cancelled before its timeout tells its worker of the shutdown. */
  void beginShutdown() {
    shuttingDown = true;
  }

  private ProbeDispatch tryDispatchProbe(WorkerConnection worker, ProbeRequest request) {
    if (!worker.canRunProbes(request.getSource().getSourceNamespaceId(), request.getProbeVersion())
        || !worker.canRunBitrateScanChunk(request)) {
      return new ProbeDispatch.Refused(ProbeRefusal.NO_COMPATIBLE_WORKER);
    }

    if (!worker.hasProbeRoom(ProbeKind.of(request))) {
      return new ProbeDispatch.Refused(ProbeRefusal.WORKERS_BUSY);
    }

    var attemptId = fromProto(request.getProbeAttemptId());
    var pending = new PendingProbe(request);

    if (!worker.probes.reserve(attemptId, pending)) {
      return new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS);
    }

    pending
        .result()
        .whenComplete(
            (_, failure) -> {
              if (pending.result().isCancelled()) {
                cancelProbeIfRequested(worker, pending, reasonForCancelledProbe());
                return;
              }

              if (failure instanceof TimeoutException) {
                // Never run transport callbacks on CompletableFuture's shared timeout thread.
                PROBE_DEADLINE_CALLBACKS.execute(
                    () ->
                        cancelProbeIfRequested(
                            worker, pending, ProbeCancelReason.PROBE_CANCEL_REASON_TIMEOUT));
              }
            });
    if (!worker.commands.startProbe(request)) {
      worker.probes.undoSend(attemptId, pending);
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

  private void cancelProbeIfRequested(
      WorkerConnection worker, PendingProbe pending, ProbeCancelReason reason) {
    // Grace includes time waiting for the writer. Publication can hold the connection
    // monitor throughout, so neither the deadline nor the cancel takes that monitor.
    pending
        .terminated()
        .orTimeout(probeCancellationTimeoutNanos, TimeUnit.NANOSECONDS)
        .exceptionally(
            failure -> {
              PROBE_DEADLINE_CALLBACKS.execute(() -> fenceUnresponsiveProbe(worker, pending));
              return null;
            });

    synchronized (worker.commands) {
      var attemptId = fromProto(pending.request().getProbeAttemptId());
      // An admitted report still holds its unit but has ended execution on the worker.
      if (!worker.probes.awaitingCancellation(attemptId, pending)) {
        return;
      }

      worker.commands.cancelProbe(pending.request().getProbeAttemptId(), reason);
    }
  }

  private void fenceUnresponsiveProbe(WorkerConnection worker, PendingProbe pending) {
    var id = fromProto(pending.request().getProbeAttemptId());
    if (worker.probes.claimTimeout(id, pending)) {
      registry.evictAfterProbeTimeout(worker, id);
    }
  }
}
