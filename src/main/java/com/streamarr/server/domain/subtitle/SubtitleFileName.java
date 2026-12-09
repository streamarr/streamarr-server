package com.streamarr.server.domain.subtitle;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the name of a subtitle file beside a media file says about its track (ADR 0097). The
 * language is a language code as the name writes it, or the tag of an English language name.
 */
@Builder
public record SubtitleFileName(
    @NonNull Optional<String> language,
    @NonNull Optional<String> title,
    boolean isForced,
    boolean isDefault,
    boolean hearingImpaired) {

  // Lombok skips its own builder() because this one exists.
  public static SubtitleFileNameBuilder builder() {
    return new SubtitleFileNameBuilder().language(Optional.empty()).title(Optional.empty());
  }

  /** Whether the file name ends in the extension of a SubRip, ASS, SSA or WebVTT file. */
  public static boolean isSubtitleFileName(@NonNull String fileName) {
    return false;
  }

  /**
   * What the subtitle file's name says, when the name is the media file's base name, then any
   * dot-separated tokens, then a subtitle extension, in any letter case. Empty otherwise.
   */
  public static Optional<SubtitleFileName> belongingTo(
      @NonNull String mediaFileName, @NonNull String subtitleFileName) {
    return Optional.empty();
  }
}
