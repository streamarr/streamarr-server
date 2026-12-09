package com.streamarr.server.properties;

import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Where the server stores subtitle documents and fonts, and how often it sweeps their attempt
 * folders. A lost folder costs only another subtitle extraction of each media file.
 */
@Validated
@ConfigurationProperties(prefix = "subtitle")
public record SubtitleProperties(
    String storagePath, @NotNull @DurationMin(minutes = 5) Duration sweepInterval) {

  public SubtitleProperties {
    if (storagePath == null || storagePath.isBlank()) {
      storagePath = Path.of(System.getProperty("java.io.tmpdir"), "streamarr-subtitles").toString();
    }
  }
}
