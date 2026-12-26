package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.remote.JobAttempts.FailureReport;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.stub.StreamObserver;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Builder
final class LiveWorkerConnectionRegistry {
  private final ConcurrentHashMap<UUID, WorkerConnection> connections = new ConcurrentHashMap<>();
  @NonNull private final WorkerSessionServerConfiguration configuration;
  @NonNull private final JobAttempts jobAttempts;
  @NonNull private final ProbeAttempts probeAttempts;
  @NonNull private final SubtitleExtractionAttempts subtitleExtractions;
  @NonNull private final WorkerCapacityMeters capacityMeters;

  private final Collection<WorkerConnection> live =
      Collections.unmodifiableCollection(connections.values());

  Collection<WorkerConnection> all() {
    return live;
  }

  Optional<WorkerConnection> find(UUID workerId) {
    return Optional.ofNullable(connections.get(workerId));
  }

  Optional<WorkerConnection> currentConnection(
      UUID workerId, Uuid session, WorkerIdentity identity) {
    return find(workerId).filter(connection -> connection.isThisWorkerSession(session, identity));
  }

  boolean isCurrent(JobAttemptRoute route) {
    return connections.get(route.registeredWorkerId) == route;
  }

  Optional<WorkerConnection> currentConnection(UUID workerId, UUID workerSessionId) {
    return find(workerId)
        .filter(connection -> connection.workerSessionId().equals(workerSessionId));
  }

  // Failure recording must be ordered with registration, disconnect and forgetFailures. Timeout
  // eviction can still detach without waiting on this monitor.
  synchronized FailureReport failJobAttempt(
      UUID workerId, UUID workerSessionId, JobAttemptFailed failed) {
    return currentConnection(workerId, workerSessionId)
        .map(connection -> jobAttempts.failJobAttempt(connection, failed))
        .orElseGet(() -> new FailureReport.Ignored(new ReportedJobAttemptEnd.Unknown()));
  }

  // Under this monitor for the same reason as a failure.
  synchronized ReportedJobAttemptEnd endJobAttemptThatMadeRoom(
      UUID workerId, UUID workerSessionId, UUID jobAttemptId) {
    return currentConnection(workerId, workerSessionId)
        .map(connection -> jobAttempts.endJobAttemptThatMadeRoom(connection, jobAttemptId))
        .orElseGet(ReportedJobAttemptEnd.Unknown::new);
  }

  // The stop can wait for a worker's stream, so it runs without this monitor. A failure report that
  // claimed a job attempt before the stop holds the monitor, so the forget comes after its record.
  void stopStreamSessionAndForgetFailures(StreamSessionRegistration registration) {
    try {
      stopStreamSession(registration);
    } finally {
      forgetFailures(registration);
    }
  }

  private synchronized void forgetFailures(StreamSessionRegistration registration) {
    jobAttempts.forgetFailures(registration);
  }

  void stopStreamSession(StreamSessionRegistration registration) {
    connections
        .values()
        .forEach(connection -> jobAttempts.stopStreamSession(connection, registration));
  }

  synchronized UUID register(
      UUID workerId,
      WorkerRegistration registration,
      StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    var connection =
        WorkerConnection.builder()
            .registeredWorkerId(workerId)
            .registration(registration)
            .responseObserver(responseObserver)
            .jobAttempts(jobAttempts)
            .probes(probeAttempts.openSession())
            .build();
    var replacement = installReplacing(workerId, registration, connection);
    warnIfNoBackgroundProbeCapacity(workerId, registration.getBackgroundProbeCapacity());
    capacityMeters.connected(workerId, connection);
    connection.warnIfMissingEncoders();
    if (replacement.isEmpty()) {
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

    var replaced = replacement.orElseThrow();
    replaced.connection().closeAsReplaced();
    replaced.abandonedJobs().forEach(attempt -> logAbandonedJob(attempt, "replaced"));
    log.warn(
        "Worker {} reconnected; abandoning {} active variant job(s) from its previous"
            + " connection",
        workerId,
        replaced.abandonedJobs().size());
    return connection.workerSessionId();
  }

  private Optional<Replacement> installReplacing(
      UUID workerId, WorkerRegistration registration, WorkerConnection connection) {
    return install(workerId, registration, connection)
        .map(replaced -> new Replacement(replaced, abandonAllJobsWithoutWaiting(replaced)));
  }

  // Accept before exposing either route, so no command precedes the acceptance and a failed
  // acceptance leaves nothing to undo.
  private Optional<WorkerConnection> install(
      @NonNull UUID workerId,
      @NonNull WorkerRegistration registration,
      @NonNull WorkerConnection connection) {
    connection.commands.accept(
        configuration.probeReportLimits(), configuration.subtitleReportLimits());
    subtitleExtractions.connect(
        connection.workerSessionId(), registration, connection.commands::trySend);
    return Optional.ofNullable(connections.put(workerId, connection));
  }

  private static void warnIfNoBackgroundProbeCapacity(UUID workerId, int backgroundProbeCapacity) {
    if (backgroundProbeCapacity == 0) {
      log.warn(
          "Worker {} grants a background probe capacity of 0, so it receives no background probes",
          workerId);
    }
  }

  // Only the caller that removed this registration may finish its stream.
  synchronized Optional<WorkerCommands> disconnect(UUID workerId, UUID workerSessionId) {
    var connection = connections.get(workerId);
    if (connection != null
        && connection.workerSessionId().equals(workerSessionId)
        && connections.remove(workerId, connection)) {
      capacityMeters.disconnected(workerId, connection);
      abandonAllJobsWithoutWaiting(connection)
          .forEach(attempt -> logAbandonedJob(attempt, "disconnected"));
      log.info("Worker {} disconnected", workerId);
      return Optional.of(connection.commands);
    }

    return Optional.empty();
  }

  /** This warn is the only record an abandoned job leaves — nothing else persists it. */
  private void logAbandonedJob(ActiveJobAttempt attempt, String reason) {
    log.warn(
        "Abandoning job attempt {} for stream session {} variant {} ({})",
        attempt.id,
        attempt.registration.streamSessionId(),
        attempt.job.getVariant().getVariantLabel(),
        reason);
  }

  synchronized void close() {
    var closed = List.copyOf(connections.values());
    connections.clear();
    closed.forEach(this::abandonAllJobsWithoutWaiting);
    jobAttempts.clearFailures();
  }

  void evictAfterProbeTimeout(WorkerConnection connection, UUID attemptId) {
    if (!connections.remove(connection.registeredWorkerId, connection)) {
      return;
    }

    capacityMeters.disconnected(connection.registeredWorkerId, connection);
    log.warn(
        "Cancellation on worker session {} timed out for probe {}",
        connection.workerSessionId,
        attemptId);
    abandonAllJobsWithoutWaiting(connection)
        .forEach(attempt -> logAbandonedJob(attempt, "probe cancellation timed out"));
    connection.abortAfterProbeTimeout();
  }

  private List<ActiveJobAttempt> abandonAllJobsWithoutWaiting(WorkerConnection connection) {
    connection.commands.detach();
    var drained = jobAttempts.drain(connection);
    connection.probes.drain();
    subtitleExtractions.disconnect(connection.workerSessionId);
    return drained;
  }

  private record Replacement(WorkerConnection connection, List<ActiveJobAttempt> abandonedJobs) {}
}
