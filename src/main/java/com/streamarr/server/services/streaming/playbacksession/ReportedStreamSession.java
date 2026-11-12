package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionFacts;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The variant whose job attempt a worker reported failed, and what the streaming service held for
 * that start: its stream session while that start is registered, and whether it ended normally.
 */
@Builder
record ReportedStreamSession(
    @NonNull String failedVariant,
    @NonNull Optional<StreamSessionFacts> streamSession,
    boolean endedNormally) {}
