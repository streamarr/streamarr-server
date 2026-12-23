package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.List;
import lombok.NonNull;

/**
 * What the source lets the viewer choose. Every format attempt plays the same source to the same
 * declaration, so the first format attempt's stream session fixes it, even when a recovery replaced
 * that one.
 */
record SourceOffer(
    @NonNull List<VideoQuality> choices, @NonNull List<ImageSubtitleTrack> imageSubtitleTracks) {

  SourceOffer {
    choices = List.copyOf(choices);
    imageSubtitleTracks = List.copyOf(imageSubtitleTracks);
  }

  static SourceOffer unknown() {
    return new SourceOffer(List.of(), List.of());
  }

  static SourceOffer of(@NonNull List<VideoQuality> choices, @NonNull MediaProbe source) {
    return new SourceOffer(choices, ImageSubtitleTrack.allOf(source));
  }
}
