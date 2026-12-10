package com.streamarr.server.domain.streaming;

import java.time.Duration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * An audio track that a stream session replacing an HLS one plays as its default track: one with no
 * audio rendition, or a TrueHD or DTS track that the HLS one encodes and the replacement copies
 * (ADR 0043). {@code position} counts from 0 among the file's audio tracks in stream order.
 */
@Builder
public record ReplacementAudioTrack(
    int position,
    @NonNull String name,
    @NonNull Optional<String> languageTag,
    @NonNull Duration mediaEnd) {}
