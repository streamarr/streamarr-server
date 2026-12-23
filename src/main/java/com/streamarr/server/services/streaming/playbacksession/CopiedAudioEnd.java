package com.streamarr.server.services.streaming.playbacksession;

import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;

/** The answer to {@code query}, which is empty when the audio is not copied or has no end. */
record CopiedAudioEnd(@NonNull CopiedAudioEndQuery query, @NonNull Optional<Duration> end) {}
