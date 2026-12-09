package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A text subtitle track of the extraction attempt that a stream session started with (ADR 0097).
 * {@code trackNumber} numbers it in the extraction and {@code position} among the file's subtitle
 * tracks in stream order. {@code isDefault} is the file's default flag.
 */
@Builder
public record SubtitleRendition(
    int trackNumber,
    int position,
    @NonNull RenditionName name,
    @NonNull Optional<OriginalDocumentFormat> originalDocument,
    @NonNull Optional<String> languageTag,
    boolean forced,
    boolean isDefault) {

  // Lombok skips its own builder() because this one exists.
  public static SubtitleRenditionBuilder builder() {
    return new SubtitleRenditionBuilder().originalDocument(Optional.empty());
  }
}
