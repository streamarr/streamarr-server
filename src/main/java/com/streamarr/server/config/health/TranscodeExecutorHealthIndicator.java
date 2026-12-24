package com.streamarr.server.config.health;

import com.streamarr.server.services.streaming.ConnectedWorkers;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

/**
 * Reports worker connectivity, available transcode capacity, and whether a connected worker has no
 * worker-verified encoder for a video codec family that the server encodes. It names no worker: the
 * worker metrics and the server's log do.
 */
@Component
@RequiredArgsConstructor
public class TranscodeExecutorHealthIndicator implements HealthIndicator {

  static final Status DEGRADED =
      new Status(
          "DEGRADED",
          "A connected worker has no worker-verified encoder for a video codec family that the"
              + " server encodes");

  private final ConnectedWorkers connectedWorkers;

  @Override
  public Health health() {
    if (!connectedWorkers.isHealthy()) {
      return Health.down().withDetail("reason", "No transcode capacity available").build();
    }

    var health = Health.up();
    if (hasWorkerMissingAnEncoder()) {
      health = Health.status(DEGRADED);
    }

    var slots = connectedWorkers.availableSlots();
    if (slots == ConnectedWorkers.UNBOUNDED_SLOTS) {
      return health.withDetail("capacity", "unbounded").build();
    }

    return health.withDetail("availableSlots", slots).build();
  }

  private boolean hasWorkerMissingAnEncoder() {
    return connectedWorkers.verifiedVideoCodecFamiliesByWorker().stream()
        .anyMatch(worker -> !worker.missingCodecFamilies().isEmpty());
  }
}
