package com.streamarr.server.services.streaming.remote.variant;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.JobAttemptPauseCommands;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.remote.JobDispatch;
import com.streamarr.server.services.streaming.remote.StreamSessionJob;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.NonNull;

public final class RemoteTranscodeExecutor
    implements ConnectedWorkers, JobAttemptControl, JobAttemptPauseCommands {

  private final WorkerSessions sessions;
  private final UUID sourceNamespaceId;
  private final RemoteVariantJobMapper jobMapper;

  public RemoteTranscodeExecutor(WorkerSessions sessions, UUID sourceNamespaceId, Path sourceRoot) {
    this.sessions = sessions;
    this.sourceNamespaceId = sourceNamespaceId;
    jobMapper = new RemoteVariantJobMapper(sourceNamespaceId, sourceRoot);
  }

  @Override
  public TranscodeHandle start(TranscodeRequest request) {
    return sessions
        .dispatch(jobOf(request), request.pinnedEncoder())
        .map(accepted -> handleFor(accepted, request))
        .orElseThrow(
            () -> new TranscodeException("No connected transcode worker can run this variant"));
  }

  @Override
  public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
    return switch (sessions.dispatchTo(target, jobOf(request), request.pinnedEncoder())) {
      case JobDispatch.Dispatched accepted ->
          new TargetedStart.Accepted(handleFor(accepted, request));
      case JobDispatch.Refused(var reason) -> new TargetedStart.Refused(reason);
    };
  }

  private StreamSessionJob jobOf(TranscodeRequest request) {
    return StreamSessionJob.builder()
        .registration(request.registration())
        .job(jobMapper.map(request))
        .viewerStatusSource(request.viewerStatusSource())
        .preemptionPolicy(request.preemptionPolicy())
        .build();
  }

  private static TranscodeHandle handleFor(
      JobDispatch.Dispatched accepted, TranscodeRequest request) {
    return TranscodeHandle.remoteDispatch(
        accepted.jobAttemptId(), TranscodeStatus.ACTIVE, request.startSequenceNumber());
  }

  @Override
  public void sendViewerStatus(@NonNull UUID jobAttemptId, @NonNull ViewerStatusSource source) {
    sessions.sendViewerStatus(jobAttemptId, source);
  }

  @Override
  public void stop(@NonNull StreamSessionRegistration registration) {
    sessions.stopStreamSession(registration);
  }

  @Override
  public void stopAndForgetFailures(@NonNull StreamSessionRegistration registration) {
    sessions.stopStreamSessionAndForgetFailures(registration);
  }

  @Override
  public void stopVariant(
      @NonNull StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    sessions.stopVariant(registration, variantLabel, attemptId);
  }

  @Override
  public boolean stopLeftVariant(@NonNull LeftVariantStop stop) {
    return sessions.stopLeftVariant(stop);
  }

  @Override
  public void yieldToSeek(
      @NonNull ExecutionTargetId target,
      @NonNull Set<UUID> jobAttemptIds,
      @NonNull Duration holdLimit) {
    sessions.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  @Override
  public void holdBack(
      @NonNull ExecutionTargetId target, @NonNull Map<UUID, Duration> releaseAfterByJobAttempt) {
    sessions.holdBack(target, releaseAfterByJobAttempt);
  }

  @Override
  public boolean isRunning(@NonNull StreamSessionRegistration registration, String variantLabel) {
    return sessions.isRunning(registration, variantLabel);
  }

  @Override
  public boolean isRunningWithoutKnownFailure(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    return sessions.isRunningWithoutKnownFailure(registration, variantLabel);
  }

  @Override
  public boolean hasStarted(@NonNull UUID jobAttemptId) {
    return sessions.hasStarted(jobAttemptId);
  }

  @Override
  public Optional<ExecutionTargetId> runningExecutionTarget(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    return sessions.runningExecutionTarget(registration, variantLabel);
  }

  @Override
  public boolean choosesPausesAndMakesRoom(ExecutionTargetId target) {
    return sessions.choosesPausesAndMakesRoom(target);
  }

  @Override
  public Optional<TranscodeFailure> terminalFailure(
      @NonNull StreamSessionRegistration registration) {
    return sessions.terminalFailure(registration);
  }

  @Override
  public boolean hasHardwareEncoderFailed(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    return sessions.hasHardwareEncoderFailed(registration, variantLabel);
  }

  @Override
  public Optional<ExecutionTargetId> refusedCopyStart(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return sessions.refusedCopyStart(registration, jobAttemptId);
  }

  @Override
  public Optional<ExecutionTargetId> takeStartRefusedAsFull(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return sessions.takeStartRefusedAsFull(registration, jobAttemptId);
  }

  @Override
  public Optional<ExecutionTargetId> takeStopToMakeRoom(
      @NonNull StreamSessionRegistration registration, UUID jobAttemptId) {
    return sessions.takeStopToMakeRoom(registration, jobAttemptId);
  }

  @Override
  public boolean isHealthy() {
    return sessions.hasConnectedWorker(sourceNamespaceId);
  }

  @Override
  public int availableSlots() {
    return sessions.availableSlots(sourceNamespaceId);
  }

  @Override
  public int availableSlots(@NonNull VariantRequirements requirements) {
    return sessions.availableSlots(
        sourceNamespaceId,
        RemoteVariantJobMapper.decision(requirements.decision()),
        requirements.pinnedEncoder());
  }

  @Override
  public Set<ExecutionTargetId> executionTargets(@NonNull VariantRequirements requirements) {
    return sessions.eligibleWorkers(
        sourceNamespaceId,
        RemoteVariantJobMapper.decision(requirements.decision()),
        requirements.pinnedEncoder());
  }

  @Override
  public EncoderInventory encoders(@NonNull EncoderInventory.Scope scope) {
    return sessions.encoders(sourceNamespaceId, scope);
  }

  @Override
  public EncoderInventory encoders(
      @NonNull EncoderInventory.Scope scope, @NonNull TranscodeDecision decision) {
    return sessions.encoders(sourceNamespaceId, scope, RemoteVariantJobMapper.decision(decision));
  }

  @Override
  public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
    return sessions.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId);
  }

  @Override
  public List<WorkerVideoCopySupport> videoCopySupportByWorker() {
    return sessions.videoCopySupportByWorker(sourceNamespaceId);
  }

  @Override
  public boolean deliversAudioRenditions() {
    return sessions.deliversAudioRenditions(sourceNamespaceId);
  }
}
