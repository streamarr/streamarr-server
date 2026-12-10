package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session that a playback session reserved: what it may do to the video, and what the
 * playback session plays once it direct-plays or copies, or once it encodes.
 */
@Builder
record PlannedStreamSession(
    @NonNull UUID streamSessionId,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull Optional<String> softwareEncodeCodecFamily,
    @NonNull PlayingChoice playsWhenCopying,
    @NonNull PlayingChoice playsWhenEncoding,
    @NonNull Boolean spendsAFormatAttempt) {}
