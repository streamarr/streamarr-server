package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportObserver;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ReportProbeAttemptRequest;
import com.streamarr.transcode.v1.ReportProbeAttemptResponse;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import io.grpc.stub.StreamObserver;

final class WorkerSessionGrpcService
    extends TranscodeWorkerServiceGrpc.TranscodeWorkerServiceImplBase {

  private final LiveWorkerConnectionRegistry workerConnections;
  private final WorkerSessionEvents events;
  private final SegmentUploadCalls segmentUploadCalls;
  private final ProbeReportCalls probeReportCalls;

  WorkerSessionGrpcService(
      LiveWorkerConnectionRegistry workerConnections, SegmentStore segmentStore) {
    this.workerConnections = workerConnections;
    events = new WorkerSessionEvents(workerConnections);
    segmentUploadCalls = new SegmentUploadCalls(workerConnections, segmentStore);
    probeReportCalls = new ProbeReportCalls(workerConnections);
  }

  @Override
  public StreamObserver<EstablishWorkerSessionRequest> establishWorkerSession(
      StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    var authenticatedWorkerId = WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID.get();
    return events.open(authenticatedWorkerId, responseObserver);
  }

  @Override
  public StreamObserver<UploadSegmentRequest> uploadSegment(
      StreamObserver<UploadSegmentResponse> responseObserver) {
    return segmentUploadCalls.open(
        WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID.get(), responseObserver);
  }

  @Override
  public StreamObserver<ReportProbeAttemptRequest> reportProbeAttempt(
      StreamObserver<ReportProbeAttemptResponse> responseObserver) {
    return probeReportCalls.open(
        WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID.get(), responseObserver);
  }

  @Override
  public StreamObserver<ReportSubtitleExtractionAttemptRequest> reportSubtitleExtractionAttempt(
      StreamObserver<ReportSubtitleExtractionAttemptResponse> responseObserver) {
    return new SubtitleReportObserver(
        WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID.get(),
        workerConnections,
        responseObserver);
  }
}
