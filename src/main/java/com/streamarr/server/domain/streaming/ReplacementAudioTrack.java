package com.streamarr.server.domain.streaming;

import java.time.Duration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * An audio track that an HLS stream session plays in no audio rendition, and that a stream session
 * replacing it plays as its default track (ADR 0043). {@code position} counts from 0 among the
 * file's audio tracks in stream order.
 */
@Builder
public record ReplacementAudioTrack(
    int position,
    @NonNull String name,
    @NonNull Optional<String> languageTag,
    @NonNull Duration mediaEnd) {}
