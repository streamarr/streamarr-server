package com.streamarr.server.domain.media;

import java.time.Duration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * Where one stream ends, learned from its packets (ADR 0037, early ends), for the snapshot's source
 * only. Only a scanned end replaces a header-stated end or moves a session's end: a job attempt's
 * FFmpeg can stop at a read error and still complete.
 */
@Builder(toBuilder = true)
public record LearnedStreamEnd(
    @NonNull UUID mediaFileId,
    @NonNull SourceFileSnapshot snapshot,
    int streamIndex,
    @NonNull Duration endTime,
    boolean fromPacketScan) {}
