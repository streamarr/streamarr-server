package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportObserver;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportSessions;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadSessions;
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
import lombok.Builder;
import lombok.NonNull;

final class WorkerSessionGrpcService
    extends TranscodeWorkerServiceGrpc.TranscodeWorkerServiceImplBase {
  // The handlers share server lifetime. Each listener starts with fresh call budgets.
  @Builder
  record Routes(
      @NonNull WorkerSessionEvents events,
      @NonNull SegmentUploadSessions uploads,
      @NonNull WorkerProbes probes,
      @NonNull SubtitleReportSessions subtitles) {}

  private final WorkerSessionEvents events;
  private final SegmentUploadCalls segmentUploadCalls;
  private final ProbeReportCalls probeReportCalls;
  private final SubtitleReportSessions subtitleReports;

  WorkerSessionGrpcService(@NonNull Routes routes, @NonNull SegmentStore segmentStore) {
    events = routes.events();
    segmentUploadCalls = new SegmentUploadCalls(routes.uploads(), segmentStore);
    probeReportCalls = new ProbeReportCalls(routes.probes());
    subtitleReports = routes.subtitles();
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
        subtitleReports,
        responseObserver);
  }
}
