package com.streamarr.server.services.streaming;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

// A track switch whose new stream session has not stored its first media segment. The switch
// returns to its earlier choices when that stream session fails before it does (ADR 0106).
@Builder
record StartingTrackSwitch(
    @NonNull UUID streamId,
    @NonNull ChosenTrack track,
    @NonNull ViewerChoices earlierChoices,
    @NonNull Optional<Duration> earlierFixedMediaEnd) {}
