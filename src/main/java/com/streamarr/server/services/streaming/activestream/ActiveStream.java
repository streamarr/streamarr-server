package com.streamarr.server.services.streaming.activestream;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A playback session playing or preparing a stream now, as a ServerAdmin sees it (#751). {@code
 * media} is empty for a file without a matched movie or episode, and {@code timeline} and {@code
 * decision} while the current format attempt prepares.
 */
@Builder
public record ActiveStream(
    @NonNull UUID playbackSessionId,
    @NonNull UUID profileId,
    @NonNull Optional<String> profileName,
    @NonNull Optional<String> deviceName,
    @NonNull UUID mediaFileId,
    @NonNull Optional<BaseCollectable<?>> media,
    @NonNull Optional<Timeline> timeline,
    @NonNull Optional<PlaybackDecision> decision,
    @NonNull Optional<MediaTimeRange> producedRange,
    @NonNull List<String> workers) {

  public ActiveStream {
    workers = List.copyOf(workers);
  }

  /** Where the client last reported the viewer to be, and whether it played or paused there. */
  public record Timeline(int positionSeconds, @NonNull PlaybackState state) {}
}
