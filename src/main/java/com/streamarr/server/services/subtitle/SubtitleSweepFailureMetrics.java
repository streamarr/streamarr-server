package com.streamarr.server.services.subtitle;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Counts each folder that the subtitle attempt folder sweep leaves because it cannot list, read or
 * delete it, on streaming's contained failure metric under its own {@code operation} label.
 */
@Component
public class SubtitleSweepFailureMetrics {

  private static final String CONTAINED_FAILURES = "streamarr.streaming.contained_failures";

  private final Counter attemptFolderSweepFailures;

  public SubtitleSweepFailureMetrics(@NonNull MeterRegistry meterRegistry) {
    attemptFolderSweepFailures =
        Counter.builder(CONTAINED_FAILURES)
            .description(
                "Failures that streaming caught and carried on from, by the failed operation")
            .tag("operation", "subtitle_attempt_folder_sweep")
            .register(meterRegistry);
  }

  void countLeftFolder() {
    attemptFolderSweepFailures.increment();
  }
}
