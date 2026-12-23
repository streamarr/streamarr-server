package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionFacts;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the streaming service held for the start that a worker reported failed: its stream session
 * while that start is registered, and whether it ended normally.
 */
@Builder
record ReportedStreamSession(
    @NonNull Optional<StreamSessionFacts> streamSession, boolean endedNormally) {}
