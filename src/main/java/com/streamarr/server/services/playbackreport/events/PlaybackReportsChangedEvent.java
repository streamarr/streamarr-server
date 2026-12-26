package com.streamarr.server.services.playbackreport.events;

import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/**
 * Playback reports that a write shared, marked read or deletes with their Profile (ADR 0088). It is
 * published inside the writer's transaction. The deletion of old reports publishes none.
 */
public record PlaybackReportsChangedEvent(@NonNull List<UUID> playbackReportIds) {

  public PlaybackReportsChangedEvent {
    playbackReportIds = List.copyOf(playbackReportIds);
  }
}
