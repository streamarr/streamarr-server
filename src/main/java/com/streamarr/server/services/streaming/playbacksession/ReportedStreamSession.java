package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSession;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the streaming service held for a stream session that a worker reported failed: the stream
 * session as its playback session may access it, and whether it ended normally.
 */
@Builder
record ReportedStreamSession(@NonNull Optional<StreamSession> session, boolean endedNormally) {}
