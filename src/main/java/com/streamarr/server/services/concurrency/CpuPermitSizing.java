package com.streamarr.server.services.concurrency;

import lombok.Builder;

/**
 * Chooses how many {@link CpuPermits} the server runs with: a positive configured count, otherwise
 * one per available processor.
 */
@Builder
public record CpuPermitSizing(int configuredPermits, int availableProcessors) {

  public int count() {
    if (configuredPermits > 0) {
      return configuredPermits;
    }

    return availableProcessors;
  }
}
