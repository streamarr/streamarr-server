package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.StreamSession;

/** The steps of a stream session's end, for a test in another package that runs them one by one. */
public final class EndedStarts {

  private EndedStarts() {}

  /** Stops the job attempts of a start that {@code lifecycle} removed before. */
  public static void stopJobAttemptsOf(StreamSession removed, ProducerLifecycleService lifecycle) {
    lifecycle.stopEndedStreamSession(removed.getRegistration());
  }
}
