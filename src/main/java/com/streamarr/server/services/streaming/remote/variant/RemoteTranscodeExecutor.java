package com.streamarr.server.services.streaming.remote.variant;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.remote.VariantDispatch;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.NonNull;

public final class RemoteTranscodeExecutor implements TranscodeExecutor {

  private final WorkerSessionServer workerServer;
  private final UUID sourceNamespaceId;
  private final RemoteVariantJobMapper jobMapper;

  public RemoteTranscodeExecutor(
      WorkerSessionServer workerServer, UUID sourceNamespaceId, Path sourceRoot) {
    this.workerServer = workerServer;
    this.sourceNamespaceId = sourceNamespaceId;
    jobMapper = new RemoteVariantJobMapper(sourceNamespaceId, sourceRoot);
  }

  @Override
  public TranscodeHandle start(TranscodeRequest request) {
    var job = jobMapper.map(request);
    var dispatched =
        request
            .pinnedEncoder()
            .map(pinned -> workerServer.dispatch(job, pinned))
            .orElseGet(() -> workerServer.dispatch(job));
    return dispatched
        .map(dispatch -> handleFor(request, dispatch))
        .orElseThrow(
            () -> new TranscodeException("No connected transcode worker can run this variant"));
  }

  @Override
  public TranscodeHandle start(TranscodeRequest request, ExecutionTargetId target) {
    var job = jobMapper.map(request);
    var dispatched =
        request
            .pinnedEncoder()
            .map(pinned -> workerServer.dispatchTo(target, job, pinned))
            .orElseGet(() -> workerServer.dispatchTo(target, job));
    return dispatched
        .map(dispatch -> handleFor(request, dispatch))
        .orElseThrow(
            () ->
                new TranscodeException(
                    "Worker connection " + target.value() + " cannot run this variant"));
  }

  private static TranscodeHandle handleFor(TranscodeRequest request, VariantDispatch dispatch) {
    var handle =
        TranscodeHandle.remoteDispatch(
            request.attemptId(), TranscodeStatus.ACTIVE, request.startSequenceNumber());
    return dispatch.encoder().map(handle::withEncoder).orElse(handle);
  }

  @Override
  public void stop(UUID sessionId) {
    workerServer.stopStreamSession(sessionId);
  }

  @Override
  public void destroySession(UUID sessionId) {
    workerServer.destroyStreamSession(sessionId);
  }

  @Override
  public void stopVariant(UUID sessionId, String variantLabel) {
    workerServer.stopVariant(sessionId, variantLabel);
  }

  @Override
  public void yieldToSeek(
      @NonNull ExecutionTargetId target,
      @NonNull Set<UUID> jobAttemptIds,
      @NonNull Duration holdLimit) {
    workerServer.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  @Override
  public void holdBack(
      @NonNull ExecutionTargetId target, @NonNull Map<UUID, Duration> releaseAfterByJobAttempt) {
    workerServer.holdBack(target, releaseAfterByJobAttempt);
  }

  @Override
  public boolean isRunning(UUID sessionId, String variantLabel) {
    return workerServer.isRunning(sessionId, variantLabel);
  }

  @Override
  public Optional<ExecutionTargetId> runningExecutionTarget(UUID sessionId, String variantLabel) {
    return workerServer.runningExecutionTarget(sessionId, variantLabel);
  }

  @Override
  public Optional<TranscodeFailure> terminalFailure(UUID sessionId) {
    return workerServer.terminalFailure(sessionId);
  }

  @Override
  public boolean hasHardwareEncoderFailed(UUID sessionId, String variantLabel) {
    return workerServer.hasHardwareEncoderFailed(sessionId, variantLabel);
  }

  @Override
  public Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId) {
    return workerServer.refusedCopyStart(jobAttemptId);
  }

  @Override
  public boolean isHealthy() {
    return workerServer.hasConnectedWorker(sourceNamespaceId);
  }

  @Override
  public int availableSlots() {
    return workerServer.availableSlots(sourceNamespaceId);
  }

  @Override
  public int availableSlots(TranscodeDecision decision) {
    return workerServer.availableSlots(
        sourceNamespaceId, RemoteVariantJobMapper.decision(decision));
  }

  @Override
  public int availableSlots(
      @NonNull TranscodeDecision decision, @NonNull WorkerVerifiedEncoder pinnedEncoder) {
    return workerServer.availableSlots(
        sourceNamespaceId, RemoteVariantJobMapper.decision(decision), pinnedEncoder);
  }

  @Override
  public Set<ExecutionTargetId> executionTargets(TranscodeDecision decision) {
    return workerServer.eligibleWorkers(
        sourceNamespaceId, RemoteVariantJobMapper.decision(decision));
  }

  @Override
  public Set<ExecutionTargetId> executionTargets(
      @NonNull TranscodeDecision decision, @NonNull WorkerVerifiedEncoder pinnedEncoder) {
    return workerServer.eligibleWorkers(
        sourceNamespaceId, RemoteVariantJobMapper.decision(decision), pinnedEncoder);
  }

  @Override
  public Set<String> encodableVideoCodecFamilies() {
    return workerServer.encodableVideoCodecFamilies(sourceNamespaceId);
  }

  @Override
  public Set<String> hardwareEncodableVideoCodecFamilies() {
    return workerServer.hardwareEncodableVideoCodecFamilies(sourceNamespaceId);
  }

  @Override
  public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
    return workerServer.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId);
  }

  @Override
  public Set<String> verifiedHardwareVideoCodecFamilies() {
    return workerServer.verifiedHardwareVideoCodecFamilies(sourceNamespaceId);
  }

  @Override
  public List<WorkerVideoCopySupport> videoCopySupportByWorker() {
    return workerServer.videoCopySupportByWorker(sourceNamespaceId);
  }

  @Override
  public boolean deliversAudioRenditions() {
    return workerServer.deliversAudioRenditions(sourceNamespaceId);
  }

  @Override
  public List<WorkerVerifiedEncoder> encodableVideoEncoders() {
    return workerServer.encodableVideoEncoders(sourceNamespaceId);
  }

  @Override
  public List<WorkerVerifiedEncoder> verifiedVideoEncoders() {
    return workerServer.verifiedVideoEncoders(sourceNamespaceId);
  }

  @Override
  public List<WorkerVerifiedEncoder> encodableSoftwareVideoEncoders() {
    return workerServer.encodableSoftwareVideoEncoders(sourceNamespaceId);
  }

  @Override
  public List<WorkerVerifiedEncoder> verifiedSoftwareVideoEncoders() {
    return workerServer.verifiedSoftwareVideoEncoders(sourceNamespaceId);
  }
}
