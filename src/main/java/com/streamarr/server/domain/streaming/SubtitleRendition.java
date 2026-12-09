package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A text subtitle track of the subtitle extraction attempt that a stream session started with. An
 * HLS stream session serves it as a WebVTT rendition (ADR 0097), and every stream session serves
 * its original document when it has one (ADR 0112). {@code isDefault} is the file's default flag.
 */
@Builder
public record SubtitleRendition(
    int trackNumber,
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
