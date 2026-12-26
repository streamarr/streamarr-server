package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.UUID;

/**
 * Gives the viewer's status for a job attempt at the moment that its worker connection writes the
 * command. It runs under that connection's send lock, so it takes no lock that another viewer can
 * hold.
 */
@FunctionalInterface
public interface ViewerStatusSource {

  /** Has nothing for any job attempt. */
  ViewerStatusSource NONE = _ -> Optional.empty();

  /** Counts what it returns as sent. Empty when the worker already knows it all. */
  Optional<ViewerStatus> takeUpdateFor(UUID jobAttemptId);
}
