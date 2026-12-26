package com.streamarr.server.services.playbackreport.events;

import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/** The playback reports that one committed transaction changed, each named once. */
public record PlaybackReportsChangeCommittedEvent(@NonNull List<UUID> playbackReportIds) {

  public PlaybackReportsChangeCommittedEvent {
    playbackReportIds = List.copyOf(playbackReportIds);
  }
}
