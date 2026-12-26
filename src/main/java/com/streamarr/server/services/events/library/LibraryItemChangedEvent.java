package com.streamarr.server.services.events.library;

import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaType;
import java.util.List;
import java.util.UUID;

/** IDs survive deletion; entity fields are resolved from committed state by each subscriber. */
public sealed interface LibraryItemChangedEvent
    permits LibraryItemAddedEvent, LibraryItemUpdatedEvent, LibraryItemRemovedEvent {
  UUID libraryId();

  UUID itemId();

  MediaType kind();

  /**
   * What the title was certified as before the change, when the change replaced or deleted that. A
   * Profile that saw the title then still learns that it left the list.
   */
  List<ContentRating> formerCertifications();
}
