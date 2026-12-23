package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface TranscodeExecutor {

  /**
   * Sentinel returned by {@link #availableSlots()} when the executor imposes no slot limit, and by
   * {@link #availableSlots(VariantRequirements)} for an unpinned copy, which takes no slot.
   */
  int UNBOUNDED_SLOTS = Integer.MAX_VALUE;

  /**
   * Starts on the first execution target that can run the request; a pinned encoder starts only
   * where the same backend is advertised with the same keyframe-verified flag.
   */
  TranscodeHandle start(TranscodeRequest request);

  /**
   * Starts on one execution target, or answers why the target refused the start. A target that does
   * not advertise the request's pinned encoder refuses it as incompatible. Throws {@code
   * TranscodeException} when the job attempt cannot be built, as for an unmappable source.
   */
  TargetedStart start(TranscodeRequest request, ExecutionTargetId target);

  void stop(UUID sessionId);

  default void stop(StreamSessionRegistration registration) {
    stop(registration.streamSessionId());
  }

  /** Stops the stream's producers and discards retained outcomes when its session is destroyed. */
  void destroySession(UUID sessionId);

  default void destroySession(StreamSessionRegistration registration) {
    destroySession(registration.streamSessionId());
  }

  /** Stops only the named attempt if it still runs for this stream session and variant. */
  void stopVariant(UUID sessionId, String variantLabel, UUID attemptId);

  default void stopVariant(
      StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    stopVariant(registration.streamSessionId(), variantLabel, attemptId);
  }

  /**
   * Tells the execution target which of its job attempts to pause while a seek's first segment is
   * pending there, replacing the job attempts that it named before; an empty set resumes them all
   * (ADR 0044, seek priority). The target resumes each one after the hold limit at the latest.
   */
  void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit);

  /**
   * Tells the execution target which of its job attempts to hold back because they run far ahead of
   * their viewers, each with the time after which the target resumes it, replacing the job attempts
   * that it held back before; an empty map resumes them all (ADR 0044, hold-back).
   */
  void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt);

  boolean isRunning(UUID sessionId, String variantLabel);

  default boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
    return isRunning(registration.streamSessionId(), variantLabel);
  }

  /**
   * The execution target that runs the variant's job attempt. Empty when no job attempt of the
   * variant runs.
   */
  Optional<ExecutionTargetId> runningExecutionTarget(UUID sessionId, String variantLabel);

  default Optional<ExecutionTargetId> runningExecutionTarget(
      StreamSessionRegistration registration, String variantLabel) {
    return runningExecutionTarget(registration.streamSessionId(), variantLabel);
  }

  /**
   * Remains available until the stream session is destroyed, including before its handle is
   * installed.
   */
  Optional<TranscodeFailure> terminalFailure(UUID sessionId);

  default Optional<TranscodeFailure> terminalFailure(StreamSessionRegistration registration) {
    return terminalFailure(registration.streamSessionId());
  }

  /**
   * Whether the hardware encoder of one of the variant's job attempts failed (ADR 0044). Remains
   * true until the stream session is destroyed, and is true before the failure wakes the variant's
   * held segment requests.
   */
  boolean hasHardwareEncoderFailed(UUID sessionId, String variantLabel);

  default boolean hasHardwareEncoderFailed(
      StreamSessionRegistration registration, String variantLabel) {
    return hasHardwareEncoderFailed(registration.streamSessionId(), variantLabel);
  }

  /**
   * The execution target whose worker refused this job attempt of a copy because its copy cap was
   * full. Empty for any other job attempt, and once the stream session is destroyed.
   */
  Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId);

  /**
   * Removes and returns the execution target whose worker refused this job attempt because it runs
   * its maximum number of encodes (ADR 0089). Empty for any other job attempt, and after one take.
   */
  Optional<ExecutionTargetId> takeRefusedEncodeStart(UUID jobAttemptId);

  boolean isHealthy();

  int availableSlots();

  /**
   * Free slots on workers that can run the variant. An unpinned copy has {@link #UNBOUNDED_SLOTS}
   * while any worker can run it, and none otherwise.
   */
  int availableSlots(VariantRequirements requirements);

  /**
   * Eligible targets in failover order, including busy workers. A pin requires the same encoder
   * backend and keyframe verification, with the requested features on the current offer.
   */
  Set<ExecutionTargetId> executionTargets(VariantRequirements requirements);

  /**
   * Worker-verified encoders on connected workers with source access. VERIFIED includes busy
   * workers. FREE_NOW includes only workers with a free encode slot. Neither read reserves a slot.
   */
  EncoderInventory encoders(EncoderInventory.Scope scope);

  /**
   * The {@link #encoders(EncoderInventory.Scope)} read on only the workers that could run the
   * decision's job attempt apart from its encoder pin, such as one that delivers its audio.
   */
  EncoderInventory encoders(EncoderInventory.Scope scope, TranscodeDecision decision);

  /**
   * Each connected, source-accessible worker, busy or not, with the codec families it encodes with
   * a worker-verified encoder, from one view of the connections; empty when no worker can access
   * the source, so a disconnected moment never reads as workers without encoders.
   */
  List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker();

  /**
   * What each connected, source-accessible worker can deliver beyond passing a copied video stream
   * through, including busy workers (ADR 0036). A copy that needs more than passing the source
   * through runs only on a worker that delivers it.
   */
  List<WorkerVideoCopySupport> videoCopySupportByWorker();

  /**
   * Whether a connected, source-accessible worker, busy or not, delivers audio renditions (ADR
   * 0043). Sessions that no such worker can run multiplex their audio.
   */
  boolean deliversAudioRenditions();
}
