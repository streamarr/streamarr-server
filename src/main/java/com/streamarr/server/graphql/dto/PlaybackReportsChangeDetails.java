package com.streamarr.server.graphql.dto;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/**
 * One committed change to the playback reports as the schema shows it to one operation. Each field
 * reads for {@code reader} when the change is delivered, on its own, so a read that fails nulls
 * that field alone.
 */
public record PlaybackReportsChangeDetails(
    @NonNull AuthenticatedIdentity reader, @NonNull List<UUID> playbackReportIds) {

  public PlaybackReportsChangeDetails {
    playbackReportIds = List.copyOf(playbackReportIds);
  }
}
