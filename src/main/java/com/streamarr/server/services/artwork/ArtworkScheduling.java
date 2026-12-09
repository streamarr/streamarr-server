package com.streamarr.server.services.artwork;

import com.streamarr.server.domain.media.ArtworkTarget;

/** Schedules the artwork steps of a target on the scheduler of the target's artwork priority. */
public interface ArtworkScheduling {

  /**
   * Schedules the target's artwork steps to run now, in the caller's transaction, which must hold
   * the target's artwork request lock.
   */
  void scheduleSteps(ArtworkTarget target);
}
