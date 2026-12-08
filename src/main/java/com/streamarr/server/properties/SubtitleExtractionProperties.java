package com.streamarr.server.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param schedulerThreads how many subtitle extractions one server runs at once; each holds its
 *     thread while a worker reads the media file
 */
@ConfigurationProperties(prefix = "subtitle-extraction")
public record SubtitleExtractionProperties(Integer schedulerThreads) {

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
