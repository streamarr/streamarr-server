package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.JobAttemptPauseCommands;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;

/** Asks the remote executor every question. A test overrides the ones that it follows or steers. */
@RequiredArgsConstructor
class ForwardingTranscodeExecutor
    implements ConnectedWorkers, JobAttemptControl, JobAttemptPauseCommands {

  private final RemoteTranscodeExecutor delegate;

  @Override
  public boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
    return delegate.isRunning(registration, variantLabel);
  }

  @Override
  public boolean isRunningWithoutKnownFailure(
      StreamSessionRegistration registration, String variantLabel) {
    return delegate.isRunningWithoutKnownFailure(registration, variantLabel);
  }

  @Override
  public Optional<ExecutionTargetId> runningExecutionTarget(
      StreamSessionRegistration registration, String variantLabel) {
    return delegate.runningExecutionTarget(registration, variantLabel);
  }

  @Override
  public boolean hasStarted(UUID jobAttemptId) {
    return delegate.hasStarted(jobAttemptId);
  }

  @Override
  public boolean choosesPausesAndMakesRoom(ExecutionTargetId target) {
    return delegate.choosesPausesAndMakesRoom(target);
  }

  @Override
  public TranscodeHandle start(TranscodeRequest request) {
    return delegate.start(request);
  }

  @Override
  public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
    return delegate.start(request, target);
  }

  @Override
  public void sendViewerStatus(UUID jobAttemptId, ViewerStatusSource source) {
    delegate.sendViewerStatus(jobAttemptId, source);
  }

  @Override
  public void stop(StreamSessionRegistration registration) {
    delegate.stop(registration);
  }

  @Override
  public void stopAndForgetFailures(StreamSessionRegistration registration) {
    delegate.stopAndForgetFailures(registration);
  }

  @Override
  public void stopVariant(
      StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    delegate.stopVariant(registration, variantLabel, attemptId);
  }

  @Override
  public boolean stopLeftVariant(LeftVariantStop stop) {
    return delegate.stopLeftVariant(stop);
  }

  @Override
  public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    delegate.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  @Override
  public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    delegate.holdBack(target, releaseAfterByJobAttempt);
  }

  @Override
  public Optional<TranscodeFailure> terminalFailure(StreamSessionRegistration registration) {
    return delegate.terminalFailure(registration);
  }

  @Override
  public boolean hasHardwareEncoderFailed(
      StreamSessionRegistration registration, String variantLabel) {
    return delegate.hasHardwareEncoderFailed(registration, variantLabel);
  }

  @Override
  public Optional<ExecutionTargetId> refusedCopyStart(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return delegate.refusedCopyStart(registration, jobAttemptId);
  }

  @Override
  public Optional<ExecutionTargetId> takeStartRefusedAsFull(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return delegate.takeStartRefusedAsFull(registration, jobAttemptId);
  }

  @Override
  public Optional<ExecutionTargetId> takeStopToMakeRoom(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return delegate.takeStopToMakeRoom(registration, jobAttemptId);
  }

  @Override
  public boolean isHealthy() {
    return delegate.isHealthy();
  }

  @Override
  public int availableSlots() {
    return delegate.availableSlots();
  }

  @Override
  public int availableSlots(VariantRequirements requirements) {
    return delegate.availableSlots(requirements);
  }

  @Override
  public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
    return delegate.executionTargets(requirements);
  }

  @Override
  public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
    return delegate.verifiedVideoCodecFamiliesByWorker();
  }

  @Override
  public EncoderInventory encoders(EncoderInventory.Scope scope) {
    return delegate.encoders(scope);
  }

  @Override
  public EncoderInventory encoders(EncoderInventory.Scope scope, TranscodeDecision decision) {
    return delegate.encoders(scope, decision);
  }

  @Override
  public List<WorkerVideoCopySupport> videoCopySupportByWorker() {
    return delegate.videoCopySupportByWorker();
  }

  @Override
  public boolean deliversAudioRenditions() {
    return delegate.deliversAudioRenditions();
  }
}
