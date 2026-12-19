package com.streamarr.server.domain;

import com.streamarr.server.domain.media.ImageRefreshMode;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stored scan or refresh of one library, from the transaction that starts it to the one that ends
 * it. {@code statusBeforeOperation} is the idle status a stopped operation gives back.
 */
@Builder(toBuilder = true)
public record LibraryOperation(
    @NonNull UUID id,
    @NonNull UUID libraryId,
    @NonNull LibraryOperationKind kind,
    @NonNull Optional<ImageRefreshMode> imageRefreshMode,
    @NonNull LibraryStatus statusBeforeOperation,
    boolean stopRequested,
    @NonNull UUID createdBy,
    @NonNull Instant createdOn) {}
