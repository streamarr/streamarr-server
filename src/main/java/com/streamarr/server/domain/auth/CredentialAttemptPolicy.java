package com.streamarr.server.domain.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

public sealed interface CredentialAttemptPolicy {

  record Unlimited() implements CredentialAttemptPolicy {}

  @Builder(toBuilder = true)
  record Limited(
      int maximumFailures,
      @NonNull Duration failureWindow,
      @NonNull Duration throttleDuration,
      boolean resetFailuresOnSuccess,
      boolean progressive)
      implements CredentialAttemptPolicy {

    private static final Duration MAXIMUM_DURATION = Duration.ofHours(24);

    public Limited {
      if (maximumFailures <= 0) {
        throw new IllegalArgumentException("maximumFailures must be positive");
      }

      requireValidDuration(failureWindow, "failureWindow");
      requireValidDuration(throttleDuration, "throttleDuration");
    }

    /**
     * Returns the retry delay when the target's attempt limit is exhausted, or empty when the
     * attempt can proceed at {@code now}.
     */
    public Optional<Duration> retryAfter(CredentialAttemptHistory history, Instant now) {
      var end =
          progressive ? progressiveEnd(history.failures()) : lockoutEnd(history.failures(), now);
      if (end.isPresent() && end.get().isAfter(now)) {
        return Optional.of(Duration.between(now, end.get()));
      }

      // Password login can recheck a pending verification well before it would be abandoned.
      return capacityFreesAt(history, now)
          .map(freesAt -> progressive ? Duration.ofSeconds(1) : Duration.between(now, freesAt));
    }

    private Optional<Instant> progressiveEnd(List<Instant> failures) {
      if (failures.size() < maximumFailures) {
        return Optional.empty();
      }

      var last = failures.getLast();
      var windowStart = last.minus(failureWindow);
      var count = failures.stream().filter(time -> time.isAfter(windowStart)).count();
      if (count < maximumFailures) {
        return Optional.empty();
      }

      var seconds = 30L << Math.min(5, count - maximumFailures);
      return Optional.of(last.plusSeconds(Math.min(seconds, throttleDuration.toSeconds())));
    }

    private Optional<Instant> lockoutEnd(List<Instant> failures, Instant now) {
      for (var last = failures.size() - 1; last >= maximumFailures - 1; last--) {
        var first = failures.get(last - maximumFailures + 1);
        var threshold = failures.get(last);
        if (Duration.between(first, threshold).compareTo(failureWindow) > 0) {
          continue;
        }

        var lockoutEnd = threshold.plus(throttleDuration);
        if (lockoutEnd.isAfter(now)) {
          return Optional.of(lockoutEnd);
        }

        // Earlier failure groups have already completed their lockouts.
        return Optional.empty();
      }

      return Optional.empty();
    }

    private Optional<Instant> capacityFreesAt(CredentialAttemptHistory history, Instant now) {
      var windowStart = now.minus(failureWindow);
      // Strictly after: a failure exactly one window old frees its slot at that instant, which is
      // the moment a blocked client was told to retry.
      var recentFailures =
          history.failures().stream().filter(failure -> failure.isAfter(windowStart)).toList();
      var remaining = maximumFailures - recentFailures.size();
      if (history.pendingExpiries().size() < (progressive ? Math.max(1, remaining) : remaining)) {
        return Optional.empty();
      }

      return Stream.concat(
              recentFailures.stream().map(failure -> failure.plus(failureWindow)),
              history.pendingExpiries().stream())
          .min(Instant::compareTo);
    }

    private static void requireValidDuration(Duration duration, String name) {
      if (duration.isZero() || duration.isNegative() || duration.compareTo(MAXIMUM_DURATION) > 0) {
        throw new IllegalArgumentException(name + " must be positive and no longer than 24 hours");
      }
    }
  }
}
