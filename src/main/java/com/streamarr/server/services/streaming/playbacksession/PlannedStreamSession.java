package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session that a playback session reserved: the most it may do to the video, which the
 * format-failure history narrows as its command is built, and what the playback session plays once
 * it direct-plays or copies, or once it encodes.
 */
@Builder
record PlannedStreamSession(
    @NonNull UUID streamSessionId,
    @NonNull VideoFormatConstraint widestVideoFormatConstraint,
    @NonNull Optional<SoftwareContinuation> softwareContinuation,
    @NonNull PlayingChoice playsWhenCopying,
    @NonNull PlayingChoice playsWhenEncoding,
    @NonNull Boolean spendsAFormatAttempt) {}
