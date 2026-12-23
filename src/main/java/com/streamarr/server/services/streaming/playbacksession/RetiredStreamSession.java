package com.streamarr.server.services.streaming.playbacksession;

import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session that a track switch or a recovery replaced: the output it played, on the choice
 * it played, and whether it was a switch's stream session that stored no media segment.
 */
@Builder
record RetiredStreamSession(
    @NonNull FailedFormatAttempt.StreamSessionOutput output,
    @NonNull PlayingChoice playing,
    boolean startingTrackSwitch)
    implements StreamSessionRole {}
