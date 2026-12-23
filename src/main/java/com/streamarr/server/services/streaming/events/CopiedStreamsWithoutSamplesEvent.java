package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A job attempt reported copied streams that delivered no sample, so every replacement attempt
 * would fail the same way; {@code streamIndexes} holds every stream the report names with a stream
 * index, copied or encoded, and they end early in the next format attempt (ADR 0094).
 */
@Builder
public record CopiedStreamsWithoutSamplesEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel,
    @NonNull Set<Integer> streamIndexes,
    boolean namesCopiedVideoOrMultiplexedTrack) {

  public CopiedStreamsWithoutSamplesEvent {
    streamIndexes = Set.copyOf(streamIndexes);
  }

  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
