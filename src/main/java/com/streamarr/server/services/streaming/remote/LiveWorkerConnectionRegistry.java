package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.services.streaming.remote.JobAttempts.FailureReport;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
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

  // Failure recording and stream destruction must be ordered with registration and
  // disconnect. Timeout eviction can still detach without waiting on this monitor.
  synchronized FailureReport failJobAttempt(
      UUID workerId, UUID workerSessionId, JobAttemptFailed failed) {
    return currentConnection(workerId, workerSessionId)
        .map(connection -> jobAttempts.failJobAttempt(connection, failed))
        .orElseGet(() -> new FailureReport.Ignored(new ReportedJobAttemptEnd.Unknown()));
  }

  synchronized void destroyStreamSession(UUID streamSessionId) {
    try {
      stopStreamSession(streamSessionId);
    } finally {
      jobAttempts.forgetFailures(streamSessionId);
    }
  }

  void stopStreamSession(UUID streamSessionId) {
    connections
        .values()
        .forEach(connection -> jobAttempts.stopStreamSession(connection, streamSessionId));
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
    Optional<Replacement> replacement;
    // A job or probe for the new session waits until the replaced session's have ended.
    synchronized (connection) {
      replacement =
          connection.whileRegistering(() -> installReplacing(workerId, registration, connection));
    }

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
    replaced.abandonedJobs().forEach(job -> logAbandonedJob(job, "replaced"));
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

  // Hold and subtitle commands can find the provisional registration without the
  // connection monitor. Take its writer before exposing either route.
  private Optional<WorkerConnection> install(
      @NonNull UUID workerId,
      @NonNull WorkerRegistration registration,
      @NonNull WorkerConnection connection) {
    synchronized (connection.commands) {
      var replaced = connections.put(workerId, connection);
      try {
        subtitleExtractions.connect(
            connection.workerSessionId(), registration, connection.commands::trySend);
        connection.commands.accept(
            configuration.probeReportLimits(), configuration.subtitleReportLimits());
        return Optional.ofNullable(replaced);
      } catch (RuntimeException failure) {
        rollbackRegistration(workerId, connection, replaced);
        throw failure;
      }
    }
  }

  private static void warnIfNoBackgroundProbeCapacity(UUID workerId, int backgroundProbeCapacity) {
    if (backgroundProbeCapacity == 0) {
      log.warn(
          "Worker {} grants a background probe capacity of 0, so it receives no background probes",
          workerId);
    }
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

  // Only the caller that removed this registration may finish its stream.
  synchronized Optional<WorkerCommands> disconnect(UUID workerId, UUID workerSessionId) {
    var connection = connections.get(workerId);
    if (connection != null
        && connection.workerSessionId().equals(workerSessionId)
        && connections.remove(workerId, connection)) {
      capacityMeters.disconnected(workerId, connection);
      abandonAllJobsWithoutWaiting(connection).forEach(job -> logAbandonedJob(job, "disconnected"));
      log.info("Worker {} disconnected", workerId);
      return Optional.of(connection.commands);
    }

    return Optional.empty();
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

  synchronized void close() {
    var closed = List.copyOf(connections.values());
    connections.clear();
    closed.forEach(this::abandonAllJobsWithoutWaiting);
    jobAttempts.clearFailures();
  }

  // Eviction must detach before waiting on a publication that holds the registration monitor.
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
        .forEach(job -> logAbandonedJob(job, "probe cancellation timed out"));
    connection.abortAfterProbeTimeout();
  }

  private List<VariantJob> abandonAllJobsWithoutWaiting(WorkerConnection connection) {
    connection.commands.detach();
    var drained = jobAttempts.drain(connection);
    connection.probes.drain();
    subtitleExtractions.disconnect(connection.workerSessionId);
    return drained;
  }

  private record Replacement(WorkerConnection connection, List<VariantJob> abandonedJobs) {}
}
