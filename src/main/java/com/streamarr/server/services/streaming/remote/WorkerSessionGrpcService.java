package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistry.ReportedJobAttemptEnd;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportObserver;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.ReportProbeAttemptRequest;
import com.streamarr.transcode.v1.ReportProbeAttemptResponse;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class WorkerSessionGrpcService
    extends TranscodeWorkerServiceGrpc.TranscodeWorkerServiceImplBase {

  private final LiveWorkerConnectionRegistry workerConnections;
  private final SegmentUploadCalls segmentUploadCalls;
  private final ProbeReportCalls probeReportCalls;

  WorkerSessionGrpcService(
      LiveWorkerConnectionRegistry workerConnections, SegmentStore segmentStore) {
    this.workerConnections = workerConnections;
    segmentUploadCalls = new SegmentUploadCalls(workerConnections, segmentStore);
    probeReportCalls = new ProbeReportCalls(workerConnections);
  }

  @Override
  public StreamObserver<EstablishWorkerSessionRequest> establishWorkerSession(
      StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    var authenticatedWorkerId = WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID.get();
    return new RegistrationObserver(authenticatedWorkerId, responseObserver, workerConnections);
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

  private static final class RegistrationObserver
      implements StreamObserver<EstablishWorkerSessionRequest> {

    private final UUID authenticatedWorkerId;
    private final StreamObserver<EstablishWorkerSessionResponse> responseObserver;
    private final LiveWorkerConnectionRegistry workerConnections;
    private boolean registered;
    private UUID workerSessionId;

    private RegistrationObserver(
        UUID authenticatedWorkerId,
        StreamObserver<EstablishWorkerSessionResponse> responseObserver,
        LiveWorkerConnectionRegistry workerConnections) {
      this.authenticatedWorkerId = authenticatedWorkerId;
      this.responseObserver = responseObserver;
      this.workerConnections = workerConnections;
    }

    @Override
    public void onNext(EstablishWorkerSessionRequest request) {
      if (authenticatedWorkerId == null) {
        reject(Status.UNAUTHENTICATED.withDescription("Worker identity is required"));
        return;
      }
      if (registered) {
        handleSessionEvent(request);
        return;
      }
      if (!request.hasRegistration() || !request.getRegistration().hasWorker()) {
        reject(
            Status.INVALID_ARGUMENT.withDescription("Worker session must begin with registration"));
        return;
      }

      var reportedWorkerId = fromProto(request.getRegistration().getWorker().getWorkerId());
      if (!authenticatedWorkerId.equals(reportedWorkerId)) {
        reject(
            Status.PERMISSION_DENIED.withDescription(
                "Registered worker identity does not match authenticated identity"));
        return;
      }

      if (advertisesOneCodecFamilyTwice(request.getRegistration())) {
        reject(
            Status.INVALID_ARGUMENT.withDescription(
                "Worker registration lists more than one encoder for a codec family"));
        return;
      }

      workerSessionId =
          workerConnections.register(
              authenticatedWorkerId, request.getRegistration(), responseObserver);
      registered = true;
    }

    // Each encoder list names at most one encoder per codec family: video_encoders the one that
    // runs the family's jobs, software_video_encoders its software encoder.
    private static boolean advertisesOneCodecFamilyTwice(WorkerRegistration registration) {
      var capabilities = registration.getCapabilities();
      return LiveWorkerConnectionRegistry.listsOneCodecFamilyTwice(
              capabilities.getVideoEncodersList())
          || LiveWorkerConnectionRegistry.listsOneCodecFamilyTwice(
              capabilities.getSoftwareVideoEncodersList());
    }

    @Override
    public void onError(Throwable throwable) {
      log.warn(
          "Worker {} session {} control stream failed",
          authenticatedWorkerId,
          workerSessionId,
          throwable);
      if (registered) {
        workerConnections.disconnect(authenticatedWorkerId, workerSessionId);
      }
    }

    @Override
    public void onCompleted() {
      if (!registered) {
        responseObserver.onCompleted();
        return;
      }

      workerConnections
          .disconnect(authenticatedWorkerId, workerSessionId)
          .ifPresent(WorkerCommands::complete);
    }

    private void handleSessionEvent(EstablishWorkerSessionRequest request) {
      switch (request.getEventCase()) {
        case JOB_ATTEMPT_STARTED -> startJobAttempt(request.getJobAttemptStarted());
        case JOB_ATTEMPT_FAILED -> reportFailedJobAttempt(request.getJobAttemptFailed());
        case JOB_ATTEMPT_COMPLETED -> completeOrWarn(request.getJobAttemptCompleted());
        case JOB_ATTEMPT_STOPPED ->
            finishOrWarn(request.getJobAttemptStopped().getJobAttemptId(), "stopped");
        case PROBE_CAPACITY_CHANGED -> changeProbeCapacity(request.getProbeCapacityChanged());
        case PROBE_ATTEMPT_ENDED_WITHOUT_REPORT ->
            endProbeAttemptWithoutReport(request.getProbeAttemptEndedWithoutReport());
        case SUBTITLE_EXTRACTION_ATTEMPT_ENDED_WITHOUT_REPORT ->
            endSubtitleExtractionWithoutReport(
                request.getSubtitleExtractionAttemptEndedWithoutReport());
        case VIDEO_ENCODERS_CHANGED -> changeVideoEncoders(request.getVideoEncodersChanged());
        case JOB_ATTEMPT_PROGRESS ->
            workerConnections.reportProgress(
                authenticatedWorkerId, workerSessionId, request.getJobAttemptProgress());
        default ->
            log.warn(
                "Ignoring unexpected {} event on established session of worker {}",
                request.getEventCase(),
                authenticatedWorkerId);
      }
    }

    private void changeVideoEncoders(VideoEncodersChanged changed) {
      if (workerConnections.changeVideoEncoders(authenticatedWorkerId, workerSessionId, changed)) {
        log.info(
            "Worker {} now offers encoders {}",
            authenticatedWorkerId,
            changed.getVideoEncodersList().stream()
                .map(encoder -> encoder.getBackend().getEncoder())
                .toList());
        return;
      }

      log.warn(
          "Ignoring the encoders that worker {} reported: the change lists a codec family twice or"
              + " names a session that is no longer current",
          authenticatedWorkerId);
    }

    private void changeProbeCapacity(ProbeCapacityChanged changed) {
      if (workerConnections.tryChangeProbeCapacity(
          authenticatedWorkerId, workerSessionId, changed)) {
        return;
      }

      log.warn(
          "Ignoring the probe capacity that worker {} reported on a session that is no longer"
              + " current",
          authenticatedWorkerId);
    }

    private void endProbeAttemptWithoutReport(ProbeAttemptEndedWithoutReport ended) {
      var probeAttemptId = fromProto(ended.getProbeAttemptId());
      if (workerConnections.endProbeAttemptWithoutReport(
          authenticatedWorkerId, workerSessionId, probeAttemptId)) {
        log.debug(
            "Worker {} ended probe attempt {} without a probe report",
            authenticatedWorkerId,
            probeAttemptId);
        return;
      }

      log.debug(
          "Ignoring that worker {} ended probe attempt {} without a probe report: its worker"
              + " session did not start the attempt, or the attempt has already ended",
          authenticatedWorkerId,
          probeAttemptId);
    }

    private void endSubtitleExtractionWithoutReport(
        SubtitleExtractionAttemptEndedWithoutReport ended) {
      var attemptId = fromProto(ended.getSubtitleExtractionAttemptId());
      if (workerConnections.subtitleExtractions().endWithoutReport(workerSessionId, attemptId)) {
        log.debug(
            "Worker {} ended subtitle extraction attempt {} without a report",
            authenticatedWorkerId,
            attemptId);
        return;
      }

      log.debug(
          "Ignoring that worker {} ended subtitle extraction attempt {} without a report: its"
              + " worker session runs no such attempt",
          authenticatedWorkerId,
          attemptId);
    }

    private void startJobAttempt(JobAttemptStarted started) {
      log.debug(
          "Worker {} started job attempt {}",
          authenticatedWorkerId,
          fromProto(started.getJobAttemptId()));
      workerConnections.checkReportedEncoderBackend(
          authenticatedWorkerId, workerSessionId, started);
    }

    private void reportFailedJobAttempt(JobAttemptFailed failed) {
      switch (workerConnections.failJobAttempt(authenticatedWorkerId, workerSessionId, failed)) {
        case ReportedJobAttemptEnd.Released(var job) ->
            log.warn(
                "Worker {} failed variant {} of stream session {}: {}",
                authenticatedWorkerId,
                job.getVariant().getVariantLabel(),
                fromProto(job.getStreamSessionId()),
                failed.getFailure());
        case ReportedJobAttemptEnd.StoppedByServer() ->
            log.debug(
                "Worker {} reported failure {} for job attempt {}, which the server stopped",
                authenticatedWorkerId,
                failed.getFailure(),
                fromProto(failed.getJobAttemptId()));
        case ReportedJobAttemptEnd.Unknown() ->
            log.warn(
                "Worker {} failed unknown job attempt {}: {}",
                authenticatedWorkerId,
                fromProto(failed.getJobAttemptId()),
                failed.getFailure());
      }
    }

    private void finishOrWarn(Uuid jobAttemptId, String detail) {
      var attemptId = fromProto(jobAttemptId);
      logReportedEnd(
          workerConnections.endReportedJobAttempt(
              authenticatedWorkerId, workerSessionId, attemptId),
          attemptId,
          detail);
    }

    private void completeOrWarn(JobAttemptCompleted completed) {
      logReportedEnd(
          workerConnections.completeReportedJobAttempt(
              authenticatedWorkerId, workerSessionId, completed),
          fromProto(completed.getJobAttemptId()),
          "completed");
    }

    private void logReportedEnd(ReportedJobAttemptEnd end, UUID attemptId, String detail) {
      switch (end) {
        case ReportedJobAttemptEnd.Released(var job) ->
            log.debug(
                "Worker {} ended job attempt {} for stream session {} variant {} ({})",
                authenticatedWorkerId,
                attemptId,
                fromProto(job.getStreamSessionId()),
                job.getVariant().getVariantLabel(),
                detail);
        case ReportedJobAttemptEnd.StoppedByServer() ->
            log.debug(
                "Worker {} reported {} for job attempt {}, which the server stopped",
                authenticatedWorkerId,
                detail,
                attemptId);
        case ReportedJobAttemptEnd.Unknown() ->
            log.warn(
                "Worker {} reported {} for unknown job attempt {}",
                authenticatedWorkerId,
                detail,
                attemptId);
      }
    }

    private void reject(Status status) {
      log.warn(
          "Rejecting worker session of worker {}: {}",
          authenticatedWorkerId,
          status.getDescription());
      responseObserver.onError(status.asRuntimeException());
    }
  }
}
