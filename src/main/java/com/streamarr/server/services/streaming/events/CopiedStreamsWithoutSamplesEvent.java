package com.streamarr.server.services.streaming.events;

import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A job attempt reported copied streams that delivered no sample, so every replacement attempt
 * would fail the same way; the named streams end early in the next format attempt (ADR 0094).
 */
@Builder
public record CopiedStreamsWithoutSamplesEvent(
    @NonNull UUID streamSessionId,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel,
    @NonNull Set<Integer> streamIndexes) {

  public CopiedStreamsWithoutSamplesEvent {
    streamIndexes = Set.copyOf(streamIndexes);
  }
}
