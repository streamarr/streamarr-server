package com.streamarr.server.services.streaming;

import lombok.NonNull;

/** A stream session that a track switch replaced: the output it played, on the choice it played. */
record RetiredStreamSession(
    @NonNull FailedFormatAttempt.Output output, @NonNull PlayingChoice playing) {}
