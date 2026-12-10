package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import lombok.Builder;
import lombok.NonNull;

@Builder
record JobFailure(
    @NonNull UUID streamSessionId,
    @NonNull Set<Integer> streamsWithoutSamples,
    @NonNull Function<PlaybackSession, Optional<FormatAttemptReservation>> reserve) {}
