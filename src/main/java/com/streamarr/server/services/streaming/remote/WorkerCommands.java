package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.streaming.JobAttemptDescriber;
import com.streamarr.server.services.streaming.remote.protocol.ProtoUuid;
import com.streamarr.server.services.streaming.remote.protocol.RemoteJobAttemptDescriptionMapper;
import com.streamarr.server.services.streaming.remote.protocol.RemotePreemptionPolicyMapper;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadLimits;
import com.streamarr.transcode.v1.CancelProbeCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.HoldBackCommand;
import com.streamarr.transcode.v1.HoldBackJobAttempts;
import com.streamarr.transcode.v1.PauseJobAttempts;
import com.streamarr.transcode.v1.ProbeCancelReason;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.ReleaseHeldBackJobAttempts;
import com.streamarr.transcode.v1.ResumePausedJobAttempts;
import com.streamarr.transcode.v1.StartProbeCommand;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.StopVariantCommand;
import com.streamarr.transcode.v1.UpdateViewerStatusCommand;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.v1.YieldToSeekCommand;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Writes one worker session's commands, one at a time. Lock order: the send lock, then the state
 * lock. A detach takes the state lock alone, so it never waits for a send.
 */
@Slf4j
@RequiredArgsConstructor
final class WorkerCommands {

  // A worker ignores a hold or pause whose release time or hold limit is longer than this.
  private static final Duration LONGEST_WORKER_DELAY = Duration.ofNanos(Long.MAX_VALUE);

  @NonNull private final UUID workerSessionId;
  @NonNull private final WorkerIdentity worker;
  @NonNull private final StreamObserver<EstablishWorkerSessionResponse> responseObserver;
  private final Object sendLock = new Object();
  // A detach must fence queued commands even while a send is blocked in gRPC.
  private final Object stateLock = new Object();
  private boolean detached;

  void accept(
      @NonNull ProbeReportLimits probeReportLimits,
      @NonNull SubtitleReportLimits subtitleReportLimits) {
    var accepted =
        WorkerSessionAccepted.newBuilder()
            .setWorkerSessionId(toProto(workerSessionId))
            .setSendsViewerStatus(true)
            .setSegmentUploadLimit(SegmentUploadLimits.MAXIMUM_SEGMENT_UPLOADS_PER_WORKER)
            .setProbeReportLimit(ProbeReportLimits.REPORT_CALLS_PER_WORKER)
            .setProbeReportLengthLimitBytes(probeReportLimits.lengthLimitBytes())
            .setKeyframeLimit(probeReportLimits.keyframeLimit())
            .setMeasuredKeyframeIntervalLimit(probeReportLimits.measuredKeyframeIntervalLimit())
            .setProbeResultLengthLimitBytes(probeReportLimits.resultLengthLimitBytes())
            .setSubtitleDocumentLengthLimitBytes(subtitleReportLimits.documentLengthLimitBytes())
            .setSubtitleAssDocumentLengthLimitBytes(
                subtitleReportLimits.assDocumentLengthLimitBytes())
            .setSubtitlePgsDocumentLengthLimitBytes(
                subtitleReportLimits.pgsDocumentLengthLimitBytes())
            .setSubtitleFontLengthLimitBytes(subtitleReportLimits.fontLengthLimitBytes())
            .setSubtitleExtractionTrackLimit(SubtitleReportLimits.TRACK_LIMIT)
            .setSubtitleReportDataLengthLimitBytes(SubtitleReportLimits.DATA_LENGTH_LIMIT_BYTES)
            .setSubtitleFontFileNameLengthLimitBytes(
                SubtitleReportLimits.FONT_FILE_NAME_LENGTH_LIMIT_BYTES)
            .setSubtitleFontMediaTypeLengthLimitBytes(
                SubtitleReportLimits.FONT_MEDIA_TYPE_LENGTH_LIMIT_BYTES);
    synchronized (sendLock) {
      responseObserver.onNext(
          EstablishWorkerSessionResponse.newBuilder().setSessionAccepted(accepted).build());
    }
  }

  boolean startVariant(@NonNull StreamSessionJob streamSessionJob) {
    var job = streamSessionJob.job();
    var command =
        StartVariantCommand.newBuilder()
            .setTarget(worker)
            .setJob(job)
            .setPreemptionPolicy(
                RemotePreemptionPolicyMapper.toProto(streamSessionJob.preemptionPolicy()));
    synchronized (sendLock) {
      streamSessionJob
          .describer()
          .describe(fromProto(job.getJobAttemptId()))
          .map(RemoteJobAttemptDescriptionMapper::toProto)
          .ifPresent(command::setViewerStatus);
      return trySend(EstablishWorkerSessionResponse.newBuilder().setStartVariant(command).build());
    }
  }

  /** Asks the describer once no other command is being written, so the last description is new. */
  void describeJobAttempt(@NonNull UUID jobAttemptId, @NonNull JobAttemptDescriber describer) {
    synchronized (sendLock) {
      describer
          .describe(jobAttemptId)
          .map(description ->
              UpdateViewerStatusCommand.newBuilder()
                  .setTarget(worker)
                  .setJobAttemptId(toProto(jobAttemptId))
                  .setViewerStatus(RemoteJobAttemptDescriptionMapper.toProto(description)))
          .map(command ->
              EstablishWorkerSessionResponse.newBuilder().setUpdateViewerStatus(command).build())
          .ifPresent(this::trySend);
    }
  }

  void stopVariant(@NonNull Uuid jobAttemptId) {
    var command =
        StopVariantCommand.newBuilder().setTarget(worker).setJobAttemptId(jobAttemptId).build();
    trySend(EstablishWorkerSessionResponse.newBuilder().setStopVariant(command).build());
  }

  boolean startProbe(@NonNull ProbeRequest request) {
    var command = StartProbeCommand.newBuilder().setTarget(worker).setRequest(request);
    return trySend(EstablishWorkerSessionResponse.newBuilder().setStartProbe(command).build());
  }

  /** Sends the cancel only if the probe still awaits it once no other command is being written. */
  void cancelProbeIfAwaited(
      @NonNull Uuid attemptId,
      @NonNull ProbeCancelReason reason,
      @NonNull BooleanSupplier awaitingCancellation) {
    var command =
        CancelProbeCommand.newBuilder()
            .setTarget(worker)
            .setProbeAttemptId(attemptId)
            .setReason(reason)
            .build();
    synchronized (sendLock) {
      if (!awaitingCancellation.getAsBoolean()) {
        return;
      }

      trySend(EstablishWorkerSessionResponse.newBuilder().setCancelProbe(command).build());
    }
  }

  boolean yieldToSeek(@NonNull Set<UUID> jobAttemptIds, @NonNull Duration holdLimit) {
    var command = yieldCommand(jobAttemptIds, holdLimit).setTarget(worker);
    return trySend(EstablishWorkerSessionResponse.newBuilder().setYieldToSeek(command).build());
  }

  private static YieldToSeekCommand.Builder yieldCommand(
      Set<UUID> jobAttemptIds, Duration holdLimit) {
    if (jobAttemptIds.isEmpty()) {
      return YieldToSeekCommand.newBuilder()
          .setResume(ResumePausedJobAttempts.getDefaultInstance());
    }

    var pause =
        PauseJobAttempts.newBuilder()
            .addAllJobAttemptIds(jobAttemptIds.stream().map(ProtoUuid::toProto).toList());
    var schedulableHoldLimit = schedulable(holdLimit);
    pause
        .getHoldLimitBuilder()
        .setSeconds(schedulableHoldLimit.getSeconds())
        .setNanos(schedulableHoldLimit.getNano());
    return YieldToSeekCommand.newBuilder().setPause(pause);
  }

  boolean holdBack(@NonNull Map<UUID, Duration> releaseAfterByJobAttempt) {
    var command = holdBackCommand(releaseAfterByJobAttempt).setTarget(worker);
    return trySend(EstablishWorkerSessionResponse.newBuilder().setHoldBack(command).build());
  }

  private static HoldBackCommand.Builder holdBackCommand(
      Map<UUID, Duration> releaseAfterByJobAttempt) {
    if (releaseAfterByJobAttempt.isEmpty()) {
      return HoldBackCommand.newBuilder()
          .setRelease(ReleaseHeldBackJobAttempts.getDefaultInstance());
    }

    var hold = HoldBackJobAttempts.newBuilder();
    releaseAfterByJobAttempt.forEach((jobAttemptId, releaseAfter) -> {
      var schedulableReleaseAfter = schedulable(releaseAfter);
      hold.addJobAttemptsBuilder()
          .setJobAttemptId(ProtoUuid.toProto(jobAttemptId))
          .getReleaseAfterBuilder()
          .setSeconds(schedulableReleaseAfter.getSeconds())
          .setNanos(schedulableReleaseAfter.getNano());
    });
    return HoldBackCommand.newBuilder().setHold(hold);
  }

  private static Duration schedulable(Duration delay) {
    return delay.compareTo(LONGEST_WORKER_DELAY) > 0 ? LONGEST_WORKER_DELAY : delay;
  }

  /** A send can fail when the worker call died but its disconnect has not been reaped yet. */
  boolean trySend(@NonNull EstablishWorkerSessionResponse response) {
    synchronized (sendLock) {
      return !isDetached() && write(response);
    }
  }

  private boolean write(EstablishWorkerSessionResponse response) {
    try {
      responseObserver.onNext(response);
      return true;
    } catch (RuntimeException e) {
      log.warn("Failed to send command over worker session {}", workerSessionId, e);
      return false;
    }
  }

  void detach() {
    synchronized (stateLock) {
      detached = true;
    }
  }

  private boolean isDetached() {
    synchronized (stateLock) {
      return detached;
    }
  }

  void complete() {
    synchronized (sendLock) {
      responseObserver.onCompleted();
    }
  }

  void abort(@NonNull Status status) {
    synchronized (sendLock) {
      responseObserver.onError(status.asRuntimeException());
    }
  }
}
