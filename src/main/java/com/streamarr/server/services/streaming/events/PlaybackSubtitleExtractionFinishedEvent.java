package com.streamarr.server.services.streaming.events;

import java.util.UUID;
import lombok.NonNull;

/**
 * The subtitle extraction of a playback session's media file finished after the stream session of
 * its current format attempt started, and holds text tracks that the stream session does not serve.
 * Listeners read the playback session's current state.
 */
public record PlaybackSubtitleExtractionFinishedEvent(@NonNull UUID playbackSessionId) {}
