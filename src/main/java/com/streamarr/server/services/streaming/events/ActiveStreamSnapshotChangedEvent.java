package com.streamarr.server.services.streaming.events;

import java.util.UUID;
import lombok.NonNull;

/**
 * Another server instance's snapshot shows that the playback session's active stream started,
 * changed or ended, or the snapshot expired. Listeners read the stream's current state.
 */
public record ActiveStreamSnapshotChangedEvent(@NonNull UUID playbackSessionId) {}
