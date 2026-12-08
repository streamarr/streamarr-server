package com.streamarr.server.services.subtitle;

import lombok.Builder;

/**
 * The free subtitle extraction units of the connected workers, and how many of their running
 * attempts an execution still waits for.
 */
@Builder
public record SubtitleExtractionCapacity(int freeUnits, int waitedAttempts) {

  public static final SubtitleExtractionCapacity NONE = new SubtitleExtractionCapacity(0, 0);

  public SubtitleExtractionCapacity plus(SubtitleExtractionCapacity other) {
    return new SubtitleExtractionCapacity(
        freeUnits + other.freeUnits, waitedAttempts + other.waitedAttempts);
  }

  /**
   * The extractions that the server may claim beside its executions in progress. An execution in
   * progress that no attempt of a worker runs yet will take a free unit.
   */
  public int extractionsToClaim(int executionsInProgress) {
    var awaitingDispatch = Math.max(0, executionsInProgress - waitedAttempts);
    return Math.max(0, freeUnits - awaitingDispatch);
  }
}
