package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.NonNull;

/** The registration whose monitor orders its dispatches, encoder changes and report lookups. */
class JobAttemptRoute {
  final UUID registeredWorkerId;
  final UUID workerSessionId = UUID.randomUUID();
  private final WorkerIdentity worker;
  final WorkerEncoders encoders;
  // The worker uses descriptions of its job attempts, so it gets no list of the ones to pause.
  final boolean choosesPausesAndMakesRoom;
  // Commands that read no registration state take only the writer, never this monitor.
  final WorkerCommands commands;

  JobAttemptRoute(
      @NonNull UUID registeredWorkerId,
      @NonNull WorkerRegistration registration,
      @NonNull StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    this.registeredWorkerId = registeredWorkerId;
    worker = registration.getWorker();
    encoders = new WorkerEncoders(registration.getCapabilities());
    choosesPausesAndMakesRoom = registration.getCapabilities().getChoosesPausesAndMakesRoom();
    commands = new WorkerCommands(workerSessionId, worker, responseObserver);
  }

  final UUID workerSessionId() {
    return workerSessionId;
  }

  final synchronized <T> T withRegistrationLock(@NonNull Supplier<T> operation) {
    return operation.get();
  }

  final ExecutionTargetId executionTargetId() {
    return ExecutionTargetId.forWorkerSession(workerSessionId);
  }

  final boolean isThisWorkerSession(Uuid namedSessionId, WorkerIdentity namedWorker) {
    return toProto(workerSessionId).equals(namedSessionId) && worker.equals(namedWorker);
  }
}
