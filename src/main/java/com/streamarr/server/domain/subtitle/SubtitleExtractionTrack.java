package com.streamarr.server.domain.subtitle;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * One text subtitle track that a subtitle extraction reads. Its number is unique within the
 * extraction. The language tag picks the code page that repairs the track's character set, and a
 * right-to-left track has each line wrapped for right-to-left layout.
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
