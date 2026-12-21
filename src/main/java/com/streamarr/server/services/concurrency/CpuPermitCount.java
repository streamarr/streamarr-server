package com.streamarr.server.services.concurrency;

/** How many {@link CpuPermits} the server runs with, and what decided the count. */
public record CpuPermitCount(int permits, DecidedBy decidedBy) {

  public enum DecidedBy {
    SETTING,
    PROCESSORS,
    HEAP
  }
}
