package com.streamarr.server.services.streaming;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a playback session holds when it plans its next stream session. The constraint, the
 * software-only codec family and the encode choice are those of the current format attempt.
 */
@Builder
record PlaybackSessionState(
    @NonNull PlayingChoice playing,
    @NonNull PlayingChoice encodeChoice,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull Optional<String> softwareEncodeCodecFamily) {}
