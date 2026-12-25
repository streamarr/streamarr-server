package com.streamarr.server.services.streaming.activestream;

import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * An active stream as the server instance that plays it holds it in memory. A reader reads the
 * Profile's name, the device name of the viewer's sign-in and the media from PostgreSQL. {@code
 * countedBitrate} is empty when the playback session counts nothing against an upload budget.
 */
@Builder(toBuilder = true)
public record ActiveStreamState(
    @NonNull UUID playbackSessionId,
    @NonNull UUID accountId,
    @NonNull UUID profileId,
    @NonNull UUID authSessionId,
    @NonNull UUID mediaFileId,
    @NonNull Optional<ActiveStream.Timeline> timeline,
    @NonNull Optional<PlaybackDecision> decision,
    @NonNull Optional<MediaTimeRange> producedRange,
    @NonNull List<String> workers,
    @NonNull OptionalLong countedBitrate) {

  public ActiveStreamState {
    workers = List.copyOf(workers);
  }
}
