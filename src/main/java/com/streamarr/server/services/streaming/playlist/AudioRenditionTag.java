package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.RenditionCharacteristic;
import java.util.Optional;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/**
 * The attributes of one audio rendition's {@code EXT-X-MEDIA} tag in the multivariant playlist (ADR
 * 0043).
 */
@Builder
record AudioRenditionTag(
    @NonNull String name,
    @NonNull Optional<String> languageTag,
    boolean defaultTrack,
    boolean autoSelect,
    @NonNull Set<RenditionCharacteristic> characteristics,
    @NonNull String channels,
    int streamIndex) {}
