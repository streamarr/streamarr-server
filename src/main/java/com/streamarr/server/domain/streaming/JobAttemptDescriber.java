package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.UUID;

/**
 * Describes a job attempt at the moment that its worker connection writes the command. It runs
 * under that connection's send lock, so it takes no lock that another viewer can hold.
 */
@FunctionalInterface
public interface JobAttemptDescriber {

  /** Says nothing about any job attempt. */
  JobAttemptDescriber SILENT = _ -> Optional.empty();

  /** Empty when the worker already knows all that there is to say. */
  Optional<JobAttemptDescription> describe(UUID jobAttemptId);
}
