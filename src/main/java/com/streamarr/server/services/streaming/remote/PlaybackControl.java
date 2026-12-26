package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.LeftVariantStop;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class PlaybackControl {
  private final LiveWorkerConnectionRegistry registry;
  private final JobAttempts jobAttempts;

  boolean stopVariant(StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    // A stop can find the attempt from reservation through send. Before reservation it returns
    // false, even during placement checks. Playback receives its handle only after dispatch.
    return jobAttempts
        .assignment(registration, variantLabel, attemptId)
        .filter(attempt -> registry.isCurrent(attempt.route))
        .map(jobAttempts::tryStop)
        .orElse(false);
  }

  boolean stopLeftVariant(LeftVariantStop stop) {
    var registration = stop.registration();
    jobAttempts
        .assignment(registration, stop.leftLabel(), stop.attemptId())
        .filter(attempt -> registry.isCurrent(attempt.route))
        .ifPresent(attempt -> jobAttempts.tryStopIf(attempt, stop.roomStillNeeded()));
    return !isRunning(registration, stop.leftLabel());
  }

  void stopStreamSession(StreamSessionRegistration registration) {
    registry.stopStreamSession(registration);
  }

  boolean choosesPausesAndMakesRoom(ExecutionTargetId target) {
    return registry.all().stream()
        .filter(connection -> connection.executionTargetId().equals(target))
        .anyMatch(connection -> connection.choosesPausesAndMakesRoom);
  }

  void stopStreamSessionAndForgetFailures(StreamSessionRegistration registration) {
    registry.stopStreamSessionAndForgetFailures(registration);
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
