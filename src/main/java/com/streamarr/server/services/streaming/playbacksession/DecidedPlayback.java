package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.util.List;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the server decided for a playback session. {@code playbackChoice} and {@code formatChange}
 * belong to one format attempt: what it played, and why its output differs from the requested one
 * (ADR 0052). {@code decisions} holds each started format attempt's decision, the first one first.
 */
@Builder
public record DecidedPlayback(
    @NonNull VideoQuality requestedChoice,
    @NonNull VideoQuality playbackChoice,
    @NonNull Optional<PlaybackFormatChange> formatChange,
    @NonNull List<PlaybackDecision> decisions) {

  public DecidedPlayback {
    decisions = List.copyOf(decisions);
  }
}
