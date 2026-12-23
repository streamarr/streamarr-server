package com.streamarr.server.domain.media;

import java.time.Instant;
import java.util.UUID;
import lombok.NonNull;

public record DeletedItemAddedTime(
    @NonNull Key key, @NonNull Instant addedAt, @NonNull Instant leftAt) {
  public record Key(@NonNull UUID libraryId, @NonNull String providerId) {}
}
