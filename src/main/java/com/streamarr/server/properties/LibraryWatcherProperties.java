package com.streamarr.server.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "library.watcher")
public record LibraryWatcherProperties(int stabilizationPeriodSeconds) {

  public LibraryWatcherProperties {
    if (stabilizationPeriodSeconds <= 0) {
      stabilizationPeriodSeconds = 30;
    }
  }
}
