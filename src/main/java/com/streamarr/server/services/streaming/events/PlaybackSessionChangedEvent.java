package com.streamarr.server.services.streaming.events;

import java.util.UUID;
import lombok.NonNull;

/**
 * A playback session started, changed its format attempt, its playing state or how it uses the
 * upload budget, or ended. Listeners read its current state; an ended playback session has none.
 */
public record PlaybackSessionChangedEvent(@NonNull UUID playbackSessionId, @NonNull Change change) {
  public enum Change {
    PLAYBACK,
    TIMELINE
  }

  public PlaybackSessionChangedEvent(UUID playbackSessionId) {
    this(playbackSessionId, Change.PLAYBACK);
  }
}
