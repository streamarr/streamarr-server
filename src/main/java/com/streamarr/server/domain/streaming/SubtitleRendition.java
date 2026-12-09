package com.streamarr.server.domain.streaming;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A text subtitle track that an HLS stream session serves as a WebVTT rendition (ADR 0097), cut
 * from the WebVTT document of the subtitle extraction attempt that the stream session started with.
 * {@code isDefault} is the default flag that the file sets on the track.
 */
@Builder
public record SubtitleRendition(
    int trackNumber,
    @NonNull RenditionName name,
    @NonNull Optional<String> languageTag,
    boolean forced,
    boolean isDefault) {}
