package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.Builder;

@Builder
record FormatAttemptReservation(
    PlaybackSession playback, UUID retiredStreamId, Optional<ReservedFormatAttempt> next) {}
