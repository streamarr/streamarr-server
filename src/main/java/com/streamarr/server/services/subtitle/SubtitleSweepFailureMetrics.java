package com.streamarr.server.services.subtitle;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Counts, on streaming's contained failure metric, each folder that the subtitle attempt folder
 * sweep leaves because it cannot list, read or delete it, and each sweep that fails as a whole.
 */
@Component
public class SubtitleSweepFailureMetrics {

  private static final String CONTAINED_FAILURES = "streamarr.streaming.contained_failures";

  private final Counter attemptFolderSweepFailures;
  private final Counter failedSweeps;

  public SubtitleSweepFailureMetrics(@NonNull MeterRegistry meterRegistry) {
    attemptFolderSweepFailures = failuresOf("subtitle_attempt_folder_sweep", meterRegistry);
    failedSweeps = failuresOf("subtitle_attempt_folder_sweep_run", meterRegistry);
  }

  private static Counter failuresOf(String operation, MeterRegistry meterRegistry) {
    return Counter.builder(CONTAINED_FAILURES)
        .description("Failures that streaming caught and carried on from, by the failed operation")
        .tag("operation", operation)
        .register(meterRegistry);
  }

  void countLeftFolder() {
    attemptFolderSweepFailures.increment();
  }

  void countFailedSweep() {
    failedSweeps.increment();
  }
}
