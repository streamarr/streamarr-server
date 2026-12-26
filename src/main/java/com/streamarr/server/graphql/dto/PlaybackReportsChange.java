package com.streamarr.server.graphql.dto;

import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/** The ids of the playback reports that one committed change touched, each once. */
public record PlaybackReportsChange(@NonNull List<UUID> playbackReportIds) {

  public PlaybackReportsChange {
    playbackReportIds = playbackReportIds.stream().distinct().toList();
  }
}
