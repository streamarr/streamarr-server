package com.streamarr.server.services.streaming.events;

import java.util.UUID;
import lombok.NonNull;

/**
 * The stream session {@code streamSessionId}, the current one of the playback session, started
 * before its media file's subtitle extraction was stored, and that extraction holds text tracks. A
 * listener drops the event once another stream session is the current one.
 */
public record PlaybackSubtitleExtractionFinishedEvent(
    @NonNull UUID playbackSessionId, @NonNull UUID streamSessionId) {}
