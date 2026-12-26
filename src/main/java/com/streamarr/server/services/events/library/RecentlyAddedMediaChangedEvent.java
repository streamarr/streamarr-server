package com.streamarr.server.services.events.library;

import com.streamarr.server.domain.media.ContentRating;
import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/**
 * {@code formerCertifications} holds what the title was certified as before the change, when the
 * change replaced that.
 */
public record RecentlyAddedMediaChangedEvent(
    @NonNull UUID libraryId,
    @NonNull UUID itemId,
    @NonNull List<ContentRating> formerCertifications) {

  public RecentlyAddedMediaChangedEvent {
    formerCertifications = List.copyOf(formerCertifications);
  }

  public RecentlyAddedMediaChangedEvent(UUID libraryId, UUID itemId) {
    this(libraryId, itemId, List.of());
  }
}
