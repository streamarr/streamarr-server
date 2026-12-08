package com.streamarr.server.properties;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where the server stores subtitle documents and fonts. A lost folder costs only another subtitle
 * extraction of each media file.
 */
@ConfigurationProperties(prefix = "subtitle")
public record SubtitleProperties(String storagePath) {

  public SubtitleProperties {
    if (storagePath == null || storagePath.isBlank()) {
      storagePath = Path.of(System.getProperty("java.io.tmpdir"), "streamarr-subtitles").toString();
    }
  }
}
