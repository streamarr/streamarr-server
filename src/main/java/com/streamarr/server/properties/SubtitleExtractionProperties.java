package com.streamarr.server.properties;

import java.time.Duration;
import lombok.Builder;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Subtitle extraction settings: how many extractions one server runs at once, how long an attempt
 * runs before the server cancels it as a failed attempt, and the longest document and font that a
 * worker may report.
 */
@Builder
@ConfigurationProperties(prefix = "subtitle-extraction")
public record SubtitleExtractionProperties(
    Integer schedulerThreads,
    Duration timeout,
    Long documentLengthLimitBytes,
    Long fontLengthLimitBytes) {

  private static final int DEFAULT_SCHEDULER_THREADS = 4;

  public SubtitleExtractionProperties {
    if (schedulerThreads == null) {
      schedulerThreads = DEFAULT_SCHEDULER_THREADS;
    }

    if (schedulerThreads < 1) {
      throw new IllegalArgumentException("Subtitle extraction scheduler threads must be positive");
    }
  }
}
