package com.streamarr.server.services.events.library;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaType;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

@Builder
public record LibraryItemUpdatedEvent(
    @NonNull UUID libraryId,
    @NonNull UUID itemId,
    @NonNull MediaType kind,
    @NonNull LibraryItemAudience audience,
    @Singular List<ContentRating> formerCertifications)
    implements LibraryItemChangedEvent {

  public LibraryItemUpdatedEvent {
    formerCertifications = List.copyOf(formerCertifications);
  }

  /** The change left the item's certifications as they were. */
  public static LibraryItemUpdatedEvent forEveryProfile(
      @NonNull BaseCollectable<?> item, @NonNull MediaType kind) {
    return forEveryProfile(item, kind, List.of());
  }

  public static LibraryItemUpdatedEvent forEveryProfile(
      @NonNull BaseCollectable<?> item,
      @NonNull MediaType kind,
      @NonNull List<ContentRating> formerCertifications) {
    return new LibraryItemUpdatedEvent(
        item.getLibrary().getId(),
        item.getId(),
        kind,
        LibraryItemAudience.everyProfile(),
        formerCertifications);
  }
}
