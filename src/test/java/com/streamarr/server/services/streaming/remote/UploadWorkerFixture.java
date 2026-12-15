package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.remote.upload.SegmentUploadSessions;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.stub.StreamObserver;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;

public record UploadWorkerFixture(
    UUID workerSessionId, SegmentUploadSessions uploads, Optional<VariantDispatch> dispatch) {

  public static SegmentUploadSessions disconnected() {
    return LiveWorkerConnectionRegistryFixture.defaultRegistry().uploads;
  }

  @Builder
  private static UploadWorkerFixture dispatchToWorker(
      UUID workerId, WorkerRegistration registration, VariantJob job) {
    var connections = LiveWorkerConnectionRegistryFixture.defaultRegistry();
    var sessionId =
        connections.connections.register(workerId, registration, noOpResponseObserver());
    return new UploadWorkerFixture(
        sessionId, connections.uploads, connections.placement.dispatch(job, Optional.empty()));
  }

  private static <T> StreamObserver<T> noOpResponseObserver() {
    return new StreamObserver<>() {
      @Override
      public void onNext(T value) {
        // No response is relevant to this reclaim test.
      }

      @Override
      public void onError(Throwable throwable) {
        // No response is relevant to this reclaim test.
      }

      @Override
      public void onCompleted() {
        // No response is relevant to this reclaim test.
      }
    };
  }
}
