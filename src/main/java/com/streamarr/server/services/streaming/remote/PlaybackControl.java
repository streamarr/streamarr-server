package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.LeftVariantStop;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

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

  boolean stopVariant(StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    // A stop can find the attempt from reservation through send. Before reservation it returns
    // false, even during placement checks. Playback receives its handle only after dispatch.
    return jobAttempts
        .assignment(registration, variantLabel, attemptId)
        .filter(attempt -> registry.isCurrent(attempt.route))
        .map(jobAttempts::tryStop)
        .orElse(false);
  }

  // Asks before the stop, which can wait for a segment publication, and again when it is sent.
  boolean stopLeftVariant(LeftVariantStop stop) {
    var registration = stop.registration();
    BooleanSupplier requestedRuns = () -> isRunning(registration, stop.requestedLabel());
    if (!requestedRuns.getAsBoolean()) {
      return false;
    }

    jobAttempts
        .assignment(registration, stop.leftLabel(), stop.attemptId())
        .filter(attempt -> registry.isCurrent(attempt.route))
        .ifPresent(attempt -> jobAttempts.tryStopIf(attempt, requestedRuns));
    return !isRunning(registration, stop.leftLabel());
  }

  void stopStreamSession(StreamSessionRegistration registration) {
    registry.stopStreamSession(registration);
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

  void destroyStreamSession(StreamSessionRegistration registration) {
    registry.destroyStreamSession(registration);
  }

  boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
    return runningExecutionTarget(registration, variantLabel).isPresent();
  }

  Optional<ExecutionTargetId> runningExecutionTarget(
      StreamSessionRegistration registration, String variantLabel) {
    return jobAttempts
        .runningRoutes(registration, variantLabel)
        .filter(registry::isCurrent)
        .map(JobAttemptRoute::executionTargetId)
        .findFirst();
  }
}
