package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.stub.StreamObserver;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.NonNull;

/** The registration whose monitor orders dispatch, publication and stop for a job attempt. */
class JobAttemptRoute {
  final UUID registeredWorkerId;
  final UUID workerSessionId = UUID.randomUUID();
  private final WorkerIdentity worker;
  final WorkerEncoders encoders;
  // Commands that read no registration state take only the writer, never this monitor.
  final WorkerCommands commands;

  // The job attempts the server stopped and whose end the worker has yet to report.
  private final Set<UUID> stopped = new HashSet<>();

  JobAttemptRoute(
      @NonNull UUID registeredWorkerId,
      @NonNull WorkerRegistration registration,
      @NonNull StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    this.registeredWorkerId = registeredWorkerId;
    worker = registration.getWorker();
    encoders = new WorkerEncoders(registration.getCapabilities());
    commands = new WorkerCommands(workerSessionId, worker, responseObserver);
  }

  final UUID workerSessionId() {
    return workerSessionId;
  }

  final synchronized void markStopped(UUID jobAttemptId) {
    stopped.add(jobAttemptId);
  }

  /** Whether the server had stopped this job attempt; it no longer counts it as stopped. */
  final synchronized boolean forgetStopped(UUID jobAttemptId) {
    return stopped.remove(jobAttemptId);
  }

  final synchronized <T> T withRegistrationLock(@NonNull Supplier<T> operation) {
    return operation.get();
  }

  final synchronized void withRegistrationLock(@NonNull Runnable operation) {
    operation.run();
  }

  final ExecutionTargetId executionTargetId() {
    return ExecutionTargetId.forWorkerSession(workerSessionId);
  }

  final boolean isThisWorkerSession(Uuid namedSessionId, WorkerIdentity namedWorker) {
    return toProto(workerSessionId).equals(namedSessionId) && worker.equals(namedWorker);
  }
}
