package com.streamarr.server.domain.streaming.headroom;

/**
 * The share of the host's CPU that a worker and its FFmpeg processes may use, in cores: the smaller
 * of what the worker's CPU affinity and its CPU quota allow (ADR 0044).
 */
public record CpuLimit(double cores) {

  public CpuLimit {
    if (!Double.isFinite(cores) || cores <= 0) {
      throw new IllegalArgumentException("A CPU limit needs a positive number of cores: " + cores);
    }
  }
}
