package com.streamarr.server.properties;

import java.time.Duration;
import lombok.Builder;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param resultCheckInterval how long a scan or refresh groups the targets that stored results name
 * @param taskResultCheckInterval the same for an admitted task, which keeps its admission meanwhile
 */
@Builder
@ConfigurationProperties(prefix = "artwork.runs")
public record ArtworkRunProperties(Duration resultCheckInterval, Duration taskResultCheckInterval) {

  private static final Duration DEFAULT_RESULT_CHECK_INTERVAL = Duration.ofSeconds(2);
  private static final Duration DEFAULT_TASK_RESULT_CHECK_INTERVAL = Duration.ofMillis(100);

  public ArtworkRunProperties {
    if (resultCheckInterval == null) {
      resultCheckInterval = DEFAULT_RESULT_CHECK_INTERVAL;
    }

    if (taskResultCheckInterval == null) {
      taskResultCheckInterval = DEFAULT_TASK_RESULT_CHECK_INTERVAL;
    }

    if (!resultCheckInterval.isPositive()) {
      throw new IllegalArgumentException("Artwork result check interval must be positive");
    }

    if (!taskResultCheckInterval.isPositive()) {
      throw new IllegalArgumentException("Artwork task result check interval must be positive");
    }
  }
}
