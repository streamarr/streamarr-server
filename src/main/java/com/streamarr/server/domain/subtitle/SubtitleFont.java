package com.streamarr.server.domain.subtitle;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A font of the media file, named by the index of its attachment stream. The file name and the
 * media type are what the worker reported; neither is ever read as a path.
 */
@Builder
public record SubtitleFont(
    int streamIndex,
    @NonNull Optional<String> fileName,
    @NonNull Optional<String> mediaType,
    @NonNull SubtitleFontOutcome outcome) {

  public static class SubtitleFontBuilder {
    private Optional<String> fileName = Optional.empty();
    private Optional<String> mediaType = Optional.empty();
  }
}
