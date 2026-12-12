package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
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
   * {@link #availableSlots(TranscodeDecision)} for a copy, which takes no slot.
   */
  int UNBOUNDED_SLOTS = Integer.MAX_VALUE;

  /**
   * Starts on the first execution target that can run the request; a pinned encoder starts only
   * where the same backend is advertised with the same keyframe-verified flag. The handle carries
   * the accepting target's worker-verified encoder for an encode.
   */
  TranscodeHandle start(TranscodeRequest request);

  /**
   * Starts on one execution target. Throws {@code TranscodeException} when it refuses or cannot
   * start the producer, or does not advertise the request's pinned encoder.
   */
  TranscodeHandle start(TranscodeRequest request, ExecutionTargetId target);

  void stop(UUID sessionId);

  /** Stops the stream's producers and discards retained outcomes when its session is destroyed. */
  void destroySession(UUID sessionId);

  void stopVariant(UUID sessionId, String variantLabel);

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

  /**
   * The execution target that runs the variant's job attempt. Empty when no job attempt of the
   * variant runs.
   */
  Optional<ExecutionTargetId> runningExecutionTarget(UUID sessionId, String variantLabel);

  /**
   * Remains available until the stream session is destroyed, including before its handle is
   * installed.
   */
  Optional<TranscodeFailure> terminalFailure(UUID sessionId);

  /**
   * Whether the hardware encoder of one of the variant's job attempts failed (ADR 0044). Remains
   * true until the stream session is destroyed, and is true before the failure wakes the variant's
   * held segment requests.
   */
  boolean hasHardwareEncoderFailed(UUID sessionId, String variantLabel);

  /**
   * The execution target whose worker refused this job attempt of a copy because its copy cap was
   * full. Empty for any other job attempt, and once the stream session is destroyed.
   */
  Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId);

  boolean isHealthy();

  int availableSlots();

  /**
   * Free slots on the workers that can run a producer with this decision. A copy takes no slot, so
   * a copy has {@link #UNBOUNDED_SLOTS} while any worker can run it, and none otherwise. An encode
   * has the free slots of the workers that can encode the decision's video codec family.
   */
  int availableSlots(TranscodeDecision decision);

  /**
   * Free slots on the workers that can run a later job attempt of a variant with this decision
   * pinned to this worker-verified encoder: only workers that advertise the same encoder backend
   * with the same keyframe-verified flag for its codec family.
   */
  int availableSlots(TranscodeDecision decision, WorkerVerifiedEncoder pinnedEncoder);

  /**
   * Identities eligible to run a producer with this decision right now: any worker for a copy, and
   * for an encode only a worker that can encode the decision's video codec family. Iteration order
   * drives failover order.
   */
  Set<ExecutionTargetId> executionTargets(TranscodeDecision decision);

  /**
   * Identities eligible to run a later job attempt of a variant with this decision pinned to this
   * worker-verified encoder: only workers that advertise the same encoder backend with the same
   * keyframe-verified flag for its codec family. Iteration order drives failover order.
   */
  Set<ExecutionTargetId> executionTargets(
      TranscodeDecision decision, WorkerVerifiedEncoder pinnedEncoder);

  /**
   * The video codec families, such as {@code h264} or {@code av1}, that a connected worker with a
   * free slot can encode with a worker-verified encoder. An encode of any other family has no
   * execution target now.
   */
  Set<String> encodableVideoCodecFamilies();

  /**
   * The video codec families that a connected worker with a free slot can encode with a
   * worker-verified hardware encoder.
   */
  Set<String> hardwareEncodableVideoCodecFamilies();

  /**
   * Each connected, source-accessible worker, busy or not, with the codec families it encodes with
   * a worker-verified encoder, from one view of the connections; empty when no worker can access
   * the source, so a disconnected moment never reads as workers without encoders.
   */
  List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker();

  /**
   * The codec families of connected, source-accessible worker-verified hardware encoders, including
   * busy workers.
   */
  Set<String> verifiedHardwareVideoCodecFamilies();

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

  /**
   * The worker-verified encoders of connected, source-accessible workers with a free slot, with the
   * encode features that each lists (#397). An encode that needs a feature runs only on a worker
   * whose encoder of its codec family lists it.
   */
  List<WorkerVerifiedEncoder> encodableVideoEncoders();

  /**
   * The worker-verified encoders of connected, source-accessible workers, including busy workers,
   * with the encode features that each lists.
   */
  List<WorkerVerifiedEncoder> verifiedVideoEncoders();

  /**
   * The software encoders of connected, source-accessible workers with a free slot, with the encode
   * features that each lists. A software continuation runs only where one writes its range.
   */
  List<WorkerVerifiedEncoder> encodableSoftwareVideoEncoders();

  /**
   * The software encoders of connected, source-accessible workers, including busy workers, with the
   * encode features that each lists.
   */
  List<WorkerVerifiedEncoder> verifiedSoftwareVideoEncoders();
}
