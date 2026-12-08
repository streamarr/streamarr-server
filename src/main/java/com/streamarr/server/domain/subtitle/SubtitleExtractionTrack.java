package com.streamarr.server.domain.subtitle;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * One text subtitle track that a subtitle extraction reads, numbered from 0 over the media file's
 * text subtitle streams in stream order, then its subtitle files by name; the subtitles routes use
 * the number. The language tag picks the code page and right-to-left wrapping of the track's lines.
 */
@Builder(toBuilder = true)
public record SubtitleExtractionTrack(
    int trackNumber,
    @NonNull SubtitleTrackSource source,
    @NonNull Optional<String> languageTag,
    boolean rightToLeft) {

  // Lombok skips its own builder() because this one exists.
  public static SubtitleExtractionTrackBuilder builder() {
    return new SubtitleExtractionTrackBuilder().languageTag(Optional.empty());
  }
}
