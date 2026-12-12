package com.streamarr.server.services.streaming.remote.upload;

import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class SegmentUploadCalls {

  /** Receives frames after the service has already rejected an upload call. */
  private static final StreamObserver<UploadSegmentRequest> IGNORED_UPLOAD_OBSERVER =
      new StreamObserver<>() {
        @Override
        public void onNext(UploadSegmentRequest value) {
          // The response has already ended with an error.
        }

        @Override
        public void onError(Throwable throwable) {
          // The response has already ended with an error.
        }

        @Override
        public void onCompleted() {
          // The response has already ended with an error.
        }
      };

  private final SegmentUploadSessions workerConnections;
  private final SegmentStore segmentStore;
  private final SegmentUploadAdmission segmentUploadAdmission;

  public SegmentUploadCalls(SegmentUploadSessions workerConnections, SegmentStore segmentStore) {
    this.workerConnections = workerConnections;
    this.segmentStore = segmentStore;
    segmentUploadAdmission =
        new SegmentUploadAdmission(
            SegmentUploadLimits.MAXIMUM_CONCURRENT_SEGMENT_UPLOADS,
            SegmentUploadLimits.MAXIMUM_BUFFERED_SEGMENT_BYTES,
            SegmentUploadLimits.MAXIMUM_SEGMENT_UPLOADS_PER_WORKER);
  }

  public StreamObserver<UploadSegmentRequest> open(
      UUID authenticatedWorkerId, StreamObserver<UploadSegmentResponse> responseObserver) {
    if (authenticatedWorkerId == null) {
      // The identity interceptor rejects before reaching here, so this means the server was wired
      // without it. Fail closed rather than admit an upload no per-worker allowance can bound.
      log.error("Rejecting segment upload with no authenticated worker identity in context");
      responseObserver.onError(
          Status.UNAUTHENTICATED
              .withDescription("Worker identity is required")
              .asRuntimeException());
      return IGNORED_UPLOAD_OBSERVER;
    }

    return switch (segmentUploadAdmission.tryAdmit(authenticatedWorkerId)) {
      case SegmentUploadAdmission.Admitted(var ticket) ->
          SegmentUploadObserver.builder()
              .authenticatedWorkerId(authenticatedWorkerId)
              .workerConnections(workerConnections)
              .segmentStore(segmentStore)
              .responseObserver(responseObserver)
              .uploadTicket(ticket)
              .build();
      case SegmentUploadAdmission.WorkerLimitReached _ -> {
        log.warn(
            "Rejecting segment upload from worker {}: its segment upload limit is reached",
            authenticatedWorkerId);
        responseObserver.onError(SegmentUploadLimits.workerLimitRefusal());
        yield IGNORED_UPLOAD_OBSERVER;
      }
      case SegmentUploadAdmission.FleetLimitReached _ -> {
        log.warn(
            "Rejecting segment upload from worker {}: concurrent upload limit reached",
            authenticatedWorkerId);
        responseObserver.onError(
            Status.RESOURCE_EXHAUSTED
                .withDescription("Concurrent segment upload limit reached")
                .asRuntimeException());
        yield IGNORED_UPLOAD_OBSERVER;
      }
    };
  }

  // The store keeps a rendition's segment under its stream index and a variant's under the
  // variant's label (#1025).
  public static String storedSegmentName(SegmentUploadMetadata metadata) {
    if (metadata.hasAudioRenditionSegment()) {
      return SegmentNames.storedAudioRenditionSegmentName(
          metadata.getAudioRenditionSegment().getStreamIndex(), metadata.getSegmentName());
    }

    return SegmentNames.storedSegmentName(metadata.getVariantLabel(), metadata.getSegmentName());
  }
}
