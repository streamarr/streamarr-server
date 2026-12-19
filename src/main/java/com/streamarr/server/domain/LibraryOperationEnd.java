package com.streamarr.server.domain;

import java.time.Instant;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** When a library operation ended, and how. */
@Builder
public record LibraryOperationEnd(
    @NonNull UUID libraryOperationId,
    @NonNull LibraryOperationConclusion conclusion,
    @NonNull Instant endedAt) {}
