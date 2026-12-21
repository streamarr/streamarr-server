package com.streamarr.server.services.concurrency;

import lombok.NonNull;

/** How many {@link CpuPermits} the server runs with, and what decided the count. */
public record CpuPermitCount(int permits, @NonNull DecidedBy decidedBy) {

  public enum DecidedBy {
    SETTING,
    PROCESSORS,
    HEAP
  }
}
