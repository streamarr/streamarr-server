package com.streamarr.server.services.streaming.events;

import java.util.UUID;
import lombok.NonNull;

/**
 * The newest audio rendition segment that the client fetched from the stream session belongs to the
 * track at {@code streamIndex}, and the one before it did not (ADR 0043).
 */
public record FetchedAudioTrackChangedEvent(@NonNull UUID streamSessionId, int streamIndex) {}
