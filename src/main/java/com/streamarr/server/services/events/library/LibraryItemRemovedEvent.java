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
public record LibraryItemRemovedEvent(
    @NonNull UUID libraryId,
    @NonNull UUID itemId,
    @NonNull MediaType kind,
    @Singular List<ContentRating> formerCertifications)
    implements LibraryItemChangedEvent {

  public LibraryItemRemovedEvent {
    formerCertifications = List.copyOf(formerCertifications);
  }

  public static LibraryItemRemovedEvent of(
      @NonNull BaseCollectable<?> item,
      @NonNull MediaType kind,
      @NonNull List<ContentRating> formerCertifications) {
    return new LibraryItemRemovedEvent(
        item.getLibrary().getId(), item.getId(), kind, formerCertifications);
  }
}
