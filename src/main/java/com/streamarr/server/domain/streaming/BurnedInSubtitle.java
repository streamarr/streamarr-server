package com.streamarr.server.domain.streaming;

import java.util.Optional;
import lombok.NonNull;

/**
 * The image subtitle track that an encode draws into the video (ADR 0097): the track's stream index
 * in the source and its format.
 */
public record BurnedInSubtitle(int streamIndex, @NonNull ImageSubtitleFormat format) {

  /** The subtitle track as a burned-in subtitle; empty unless its format holds pictures. */
  public static Optional<BurnedInSubtitle> of(@NonNull StreamInfo track) {
    return track
        .codec()
        .flatMap(ImageSubtitleFormat::ofProbedCodec)
        .map(format -> new BurnedInSubtitle(track.index(), format));
  }
}
