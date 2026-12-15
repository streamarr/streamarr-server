package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

final class PlaybackControl {
  private static final String YIELD_COMMANDS_METRIC = "streamarr.streaming.seek_yield_commands";
  private static final String HOLD_BACK_COMMANDS_METRIC = "streamarr.streaming.hold_back_commands";
  private final Counter yieldCommands;
  private final Counter holdBackCommands;
  private final LiveWorkerConnectionRegistry registry;
  private final JobAttempts jobAttempts;

  PlaybackControl(
      LiveWorkerConnectionRegistry registry, JobAttempts jobAttempts, MeterRegistry meterRegistry) {
    this.registry = registry;
    this.jobAttempts = jobAttempts;
    yieldCommands =
        Counter.builder(YIELD_COMMANDS_METRIC)
            .description("Yield-to-seek commands that reached a worker's session stream")
            .register(meterRegistry);
    holdBackCommands =
        Counter.builder(HOLD_BACK_COMMANDS_METRIC)
            .description("Hold-back commands that reached a worker's session stream")
            .register(meterRegistry);
  }

  boolean stopVariant(UUID streamSessionId, String variantLabel, UUID attemptId) {
    // A stop can find the attempt from reservation through send. Before reservation it returns
    // false, even during placement checks. Playback receives its handle only after dispatch.
    return jobAttempts
        .assignment(streamSessionId, variantLabel, attemptId)
        .filter(attempt -> registry.isCurrent(attempt.route))
        .map(jobAttempts::tryStop)
        .orElse(false);
  }

  void stopStreamSession(UUID streamSessionId) {
    registry
        .all()
        .forEach(connection -> jobAttempts.stopStreamSession(connection, streamSessionId));
  }

  void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    for (var connection : registry.all()) {
      if (connection.executionTargetId().equals(target)
          && connection.commands.yieldToSeek(jobAttemptIds, holdLimit)) {
        yieldCommands.increment();
      }
    }
  }

  void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    for (var connection : registry.all()) {
      if (connection.executionTargetId().equals(target)
          && connection.commands.holdBack(releaseAfterByJobAttempt)) {
        holdBackCommands.increment();
      }
    }
  }

  void destroyStreamSession(UUID streamSessionId) {
    registry.withRegistryLock(() -> stopAndForget(streamSessionId));
  }

  private void stopAndForget(UUID streamSessionId) {
    try {
      stopStreamSession(streamSessionId);
    } finally {
      jobAttempts.forgetFailures(streamSessionId);
    }
  }

  boolean isRunning(UUID streamSessionId, String variantLabel) {
    return runningExecutionTarget(streamSessionId, variantLabel).isPresent();
  }

  Optional<ExecutionTargetId> runningExecutionTarget(UUID streamSessionId, String variantLabel) {
    return registry.all().stream()
        .filter(connection -> jobAttempts.isRunning(connection, streamSessionId, variantLabel))
        .map(WorkerConnection::executionTargetId)
        .findFirst();
  }
}
