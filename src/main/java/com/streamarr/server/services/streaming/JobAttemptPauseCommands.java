package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Tells an execution target which of its job attempts to pause. */
public interface JobAttemptPauseCommands {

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
}
