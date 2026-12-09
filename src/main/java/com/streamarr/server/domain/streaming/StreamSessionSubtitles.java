package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * The subtitle extraction attempt that a stream session reads (ADR 0112), and the WebVTT renditions
 * that it serves from that attempt. No attempt while no subtitle extraction of the source is
 * stored.
 */
public record StreamSessionSubtitles(
    @NonNull Optional<UUID> attemptId, @NonNull List<SubtitleRendition> renditions) {

  public StreamSessionSubtitles {
    renditions = List.copyOf(renditions);
  }

  public static StreamSessionSubtitles none() {
    return new StreamSessionSubtitles(Optional.empty(), List.of());
  }

  public static StreamSessionSubtitles of(
      @NonNull UUID attemptId, @NonNull List<SubtitleRendition> renditions) {
    return new StreamSessionSubtitles(Optional.of(attemptId), renditions);
  }
}
