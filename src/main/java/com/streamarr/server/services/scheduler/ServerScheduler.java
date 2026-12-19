package com.streamarr.server.services.scheduler;

import java.util.Arrays;
import java.util.Optional;

/** One of the db-schedulers that each server instance runs, by the name its wake-ups carry. */
public enum ServerScheduler {
  PROBE("probe", true),
  ARTWORK_PRIMARY("artwork-primary", false),
  ARTWORK_BACKGROUND("artwork-background", false),
  LIBRARY_OPERATION("library-operation", false),
  KEYFRAME_AND_BITRATE_SCAN("keyframe-and-bitrate-scan", true),
  SUBTITLE_EXTRACTION("subtitle-extraction", true);

  private final String schedulerName;
  private final boolean usesWorkerCapacity;

  ServerScheduler(String schedulerName, boolean usesWorkerCapacity) {
    this.schedulerName = schedulerName;
    this.usesWorkerCapacity = usesWorkerCapacity;
  }

  public String schedulerName() {
    return schedulerName;
  }

  boolean usesWorkerCapacity() {
    return usesWorkerCapacity;
  }

  static Optional<ServerScheduler> named(String schedulerName) {
    return Arrays.stream(values())
        .filter(scheduler -> scheduler.schedulerName.equals(schedulerName))
        .findFirst();
  }
}
