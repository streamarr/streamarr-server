package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import java.util.Optional;
import java.util.UUID;

/** Starts and stops job attempts, sends the viewer's status and answers questions about them. */
public interface JobAttemptControl {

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

  /**
   * Sends the job attempt's worker what the source has once no other command is being written to it
   * (ADR 0137). Does nothing when the source has no update, the job attempt does not run or its
   * worker does not use it. Never waits for a dispatch, a stop or a publication.
   */
  void sendViewerStatus(UUID jobAttemptId, ViewerStatusSource source);

  void stop(StreamSessionRegistration registration);

  /** Stops the job attempts of a stream session that has ended, and forgets their failures. */
  void stopAndForgetFailures(StreamSessionRegistration registration);

  /** Stops only the named attempt if it still runs for this stream session and variant. */
  void stopVariant(StreamSessionRegistration registration, String variantLabel, UUID attemptId);

  /**
   * Stops the left variant's job attempt only if the room is still needed when the command is sent
   * (ADR 0089). Answers whether the left variant's job attempt no longer runs.
   */
  boolean stopLeftVariant(LeftVariantStop stop);

  boolean isRunning(StreamSessionRegistration registration, String variantLabel);

  /**
   * Whether the variant's job attempt runs, and no failure of its stream session or of its hardware
   * encoder is known. Never waits for a dispatch or a stop, so another thread can end the job
   * attempt at once: a caller that starts or stops anything asks the other questions instead.
   */
  boolean isRunningWithoutKnownFailure(StreamSessionRegistration registration, String variantLabel);

  /**
   * Whether the worker reported that it started the job attempt. False once the job attempt has
   * ended. Never waits for a dispatch or a stop.
   */
  boolean hasStarted(UUID jobAttemptId);

  /**
   * The execution target that runs the variant's job attempt. Empty when no job attempt of the
   * variant runs.
   */
  Optional<ExecutionTargetId> runningExecutionTarget(
      StreamSessionRegistration registration, String variantLabel);

  /**
   * Whether the target's worker chooses itself which of its job attempts it pauses or stops to make
   * room (ADR 0137). False for a worker that is not connected. Never waits for a dispatch or a
   * stop.
   */
  boolean choosesPausesAndMakesRoom(ExecutionTargetId target);

  /** Remains available until the stream session ends, including before its handle is installed. */
  Optional<TranscodeFailure> terminalFailure(StreamSessionRegistration registration);

  /**
   * Whether the hardware encoder of one of the variant's job attempts failed (ADR 0044). Remains
   * true until the stream session ends, and is true before the failure wakes the variant's held
   * segment requests.
   */
  boolean hasHardwareEncoderFailed(StreamSessionRegistration registration, String variantLabel);

  /**
   * The execution target whose worker refused this job attempt of a copy because its copy cap was
   * full. Empty for any other job attempt, for a worker that makes room itself, and once the stream
   * session ends.
   */
  Optional<ExecutionTargetId> refusedCopyStart(
      StreamSessionRegistration registration, UUID jobAttemptId);

  /**
   * Removes and returns the execution target whose worker refused this job attempt as full (ADR
   * 0089): an encode, or a copy on a worker that makes room itself. Empty for any other job
   * attempt, and after one take.
   */
  Optional<ExecutionTargetId> takeStartRefusedAsFull(
      StreamSessionRegistration registration, UUID jobAttemptId);

  /**
   * Removes and returns the execution target whose worker stopped this job attempt to make room for
   * another one (ADR 0089). Empty for any other job attempt, and after one take.
   */
  Optional<ExecutionTargetId> takeStopToMakeRoom(
      StreamSessionRegistration registration, UUID jobAttemptId);
}
