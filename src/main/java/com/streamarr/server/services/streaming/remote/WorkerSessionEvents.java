package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

@Slf4j
@Builder
final class WorkerSessionEvents {
  @NonNull private final LiveWorkerConnectionRegistry connections;
  @NonNull private final JobAttemptEvents reports;
  @NonNull private final WorkerPlacement placement;
  @NonNull private final WorkerProbes probes;
  @NonNull private final SubtitleExtractionAttempts subtitles;
  @NonNull private final ApplicationEventPublisher eventPublisher;

  StreamObserver<EstablishWorkerSessionRequest> open(
      UUID authenticatedWorkerId, StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
    return new RegistrationObserver(authenticatedWorkerId, responseObserver);
  }

  private final class RegistrationObserver
      implements StreamObserver<EstablishWorkerSessionRequest> {

    private final UUID authenticatedWorkerId;
    private final StreamObserver<EstablishWorkerSessionResponse> responseObserver;
    private boolean registered;
    private UUID workerSessionId;

    private RegistrationObserver(
        UUID authenticatedWorkerId,
        StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
      this.authenticatedWorkerId = authenticatedWorkerId;
      this.responseObserver = responseObserver;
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
          connections.register(authenticatedWorkerId, request.getRegistration(), responseObserver);
      registered = true;
      eventPublisher.publishEvent(
          new WorkerCapacityGrantedEvent(EnumSet.allOf(WorkerCapacityGrantedEvent.Kind.class)));
    }

    // Each encoder list names at most one encoder per codec family: video_encoders the one that
    // runs the family's jobs, software_video_encoders its software encoder.
    private static boolean advertisesOneCodecFamilyTwice(WorkerRegistration registration) {
      var capabilities = registration.getCapabilities();
      return WorkerPlacement.listsOneCodecFamilyTwice(capabilities.getVideoEncodersList())
          || WorkerPlacement.listsOneCodecFamilyTwice(capabilities.getSoftwareVideoEncodersList());
    }

    @Override
    public void onError(Throwable throwable) {
      log.warn(
          "Worker {} session {} control stream failed",
          authenticatedWorkerId,
          workerSessionId,
          throwable);
      if (registered) {
        connections.disconnect(authenticatedWorkerId, workerSessionId);
      }
    }

    @Override
    public void onCompleted() {
      if (!registered) {
        responseObserver.onCompleted();
        return;
      }

      connections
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
            reports.reportProgress(
                authenticatedWorkerId, workerSessionId, request.getJobAttemptProgress());
        default ->
            log.warn(
                "Ignoring unexpected {} event on established session of worker {}",
                request.getEventCase(),
                authenticatedWorkerId);
      }
    }

    private void changeVideoEncoders(VideoEncodersChanged changed) {
      if (placement.changeVideoEncoders(authenticatedWorkerId, workerSessionId, changed)) {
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
      if (probes.tryChangeProbeCapacity(authenticatedWorkerId, workerSessionId, changed)) {
        eventPublisher.publishEvent(
            new WorkerCapacityGrantedEvent(
                Set.of(
                    WorkerCapacityGrantedEvent.Kind.PROBE,
                    WorkerCapacityGrantedEvent.Kind.KEYFRAME_PACKET_SCAN)));
        return;
      }

      log.warn(
          "Ignoring the probe capacity that worker {} reported on a session that is no longer"
              + " current",
          authenticatedWorkerId);
    }

    private void endProbeAttemptWithoutReport(ProbeAttemptEndedWithoutReport ended) {
      var probeAttemptId = fromProto(ended.getProbeAttemptId());
      if (probes.endProbeAttemptWithoutReport(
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
      if (subtitles.endWithoutReport(workerSessionId, attemptId)) {
        // The server may have stopped waiting for the attempt, whose unit stayed taken until now.
        eventPublisher.publishEvent(
            new WorkerCapacityGrantedEvent(
                Set.of(WorkerCapacityGrantedEvent.Kind.SUBTITLE_EXTRACTION)));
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
      reports.checkReportedEncoderBackend(authenticatedWorkerId, workerSessionId, started);
    }

    private void reportFailedJobAttempt(JobAttemptFailed failed) {
      switch (reports.failJobAttempt(authenticatedWorkerId, workerSessionId, failed)) {
        case ReportedJobAttemptEnd.Released(var attempt) ->
            log.warn(
                "Worker {} failed variant {} of stream session {}: {}",
                authenticatedWorkerId,
                attempt.job.getVariant().getVariantLabel(),
                attempt.registration.streamSessionId(),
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
          reports.endReportedJobAttempt(authenticatedWorkerId, workerSessionId, attemptId),
          attemptId,
          detail);
    }

    private void completeOrWarn(JobAttemptCompleted completed) {
      logReportedEnd(
          reports.completeReportedJobAttempt(authenticatedWorkerId, workerSessionId, completed),
          fromProto(completed.getJobAttemptId()),
          "completed");
    }

    private void logReportedEnd(ReportedJobAttemptEnd end, UUID attemptId, String detail) {
      switch (end) {
        case ReportedJobAttemptEnd.Released(var attempt) ->
            log.debug(
                "Worker {} ended job attempt {} for stream session {} variant {} ({})",
                authenticatedWorkerId,
                attemptId,
                attempt.registration.streamSessionId(),
                attempt.job.getVariant().getVariantLabel(),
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
