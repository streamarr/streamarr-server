package com.streamarr.server.properties;

import java.time.Duration;
import lombok.Builder;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Subtitle extraction settings: how many extractions one server runs at once, how long an attempt
 * runs before the server cancels it as a failed attempt, the longest document and font that a
 * worker may report, and whether the server requests every missing extraction once it is ready.
 */
@Builder
@ConfigurationProperties(prefix = "subtitle-extraction")
public record SubtitleExtractionProperties(
    Integer schedulerThreads,
    Duration timeout,
    Long documentLengthLimitBytes,
    Long fontLengthLimitBytes,
    Boolean backfillAtStartup) {

  private static final int DEFAULT_SCHEDULER_THREADS = 4;
  // At 8 MB/s a worker reads about 170 GB in six hours.
  private static final Duration DEFAULT_TIMEOUT = Duration.ofHours(6);
  private static final long DEFAULT_DOCUMENT_LENGTH_LIMIT_BYTES = 32L * 1024 * 1024;
  private static final long DEFAULT_FONT_LENGTH_LIMIT_BYTES = 64L * 1024 * 1024;

  public SubtitleExtractionProperties {
    if (schedulerThreads == null) {
      schedulerThreads = DEFAULT_SCHEDULER_THREADS;
    }

    if (schedulerThreads < 1) {
      throw new IllegalArgumentException("Subtitle extraction scheduler threads must be positive");
    }

    if (timeout == null) {
      timeout = DEFAULT_TIMEOUT;
    }

    if (!timeout.isPositive()) {
      throw new IllegalArgumentException("Subtitle extraction timeout must be positive");
    }

    if (documentLengthLimitBytes == null) {
      documentLengthLimitBytes = DEFAULT_DOCUMENT_LENGTH_LIMIT_BYTES;
    }

    if (documentLengthLimitBytes < 1) {
      throw new IllegalArgumentException(
          "Subtitle extraction document length limit must be positive");
    }

    if (fontLengthLimitBytes == null) {
      fontLengthLimitBytes = DEFAULT_FONT_LENGTH_LIMIT_BYTES;
    }

    if (fontLengthLimitBytes < 1) {
      throw new IllegalArgumentException("Subtitle extraction font length limit must be positive");
    }

    if (backfillAtStartup == null) {
      backfillAtStartup = true;
    }
  }
}
