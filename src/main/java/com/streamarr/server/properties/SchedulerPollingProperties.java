package com.streamarr.server.properties;

import java.time.Duration;
import lombok.Builder;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The interval between the checks that nothing prompts, for every scheduler but the probe
 * scheduler, whose interval is {@code db-scheduler.polling-interval}.
 */
@Builder
@ConfigurationProperties(prefix = "scheduler")
public record SchedulerPollingProperties(Duration pollingInterval) {

  private static final Duration DEFAULT_POLLING_INTERVAL = Duration.ofSeconds(30);

  public SchedulerPollingProperties {
    if (pollingInterval == null) {
      pollingInterval = DEFAULT_POLLING_INTERVAL;
    }

    if (!pollingInterval.isPositive()) {
      throw new IllegalArgumentException("A scheduler's polling interval must be positive");
    }
  }
}
