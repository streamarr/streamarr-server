package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemCountChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class LibraryContentsEventListener {

  private final LibraryContentsBroadcasters broadcasters;

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onItemAdded(LibraryItemAddedEvent event) {
    broadcasters.getAdditions().broadcast(event.libraryId(), event);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onItemUpdated(LibraryItemUpdatedEvent event) {
    broadcasters.getUpdates().broadcast(event.libraryId(), event);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onItemRemoved(LibraryItemRemovedEvent event) {
    broadcasters.getRemovals().broadcast(event.libraryId(), event);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onItemCountChanged(LibraryItemCountChangedEvent event) {
    broadcasters.getItemCountChanges().broadcast(event.libraryId(), event.libraryId());
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onLibraryRemoved(LibraryRemovedEvent event) {
    completeLibrary(event.libraryId());
  }

  void completeLibrary(UUID libraryId) {
    broadcasters.getRecentlyAddedMediaChanges().complete(libraryId);
    broadcasters.getAdditions().complete(libraryId);
    broadcasters.getUpdates().complete(libraryId);
    broadcasters.getRemovals().complete(libraryId);
    broadcasters.getItemCountChanges().complete(libraryId);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onRecentlyAddedMediaChanged(RecentlyAddedMediaChangedEvent event) {
    broadcasters.getRecentlyAddedMediaChanges().broadcast(event.libraryId(), event);
  }
}
