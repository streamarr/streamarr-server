package com.streamarr.server.services.library;

import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import java.time.Duration;
import lombok.Builder;
import lombok.NonNull;

/**
 * How far a probe run has come while a scan waits for it. {@code elapsed} counts from the run's
 * first request, and {@code capacity} is the connected workers'.
 */
@Builder
record ProbeRunProgress(
    int finished, int pending, @NonNull Duration elapsed, @NonNull ProbeCapacity capacity) {

  double filesPerSecond() {
    if (elapsed.isZero()) {
      return 0;
    }

    return finished * 1000.0 / elapsed.toMillis();
  }
}
