package com.streamarr.server.graphql.subscriptions;

import static java.util.Objects.requireNonNullElse;

import com.streamarr.library.v1.Certification;
import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryItemAdded;
import com.streamarr.library.v1.LibraryItemCountChanged;
import com.streamarr.library.v1.LibraryItemRemoved;
import com.streamarr.library.v1.LibraryItemUpdated;
import com.streamarr.library.v1.LibraryRemoved;
import com.streamarr.library.v1.LibraryStatusChanged;
import com.streamarr.library.v1.RecentlyAddedMediaChanged;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.services.events.library.LibraryAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemCountChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.library.ScanStopListener;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.RemovedMediaFileSessions;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Publishes this server instance's committed library changes to the other instances through NATS,
 * and hands their changes to this instance's library subscriptions and sessions. A status change
 * also wakes this instance's scans that wait for probes, so a stop on another instance ends them.
 */
@Component
@ConditionalOnNats
public class LibraryEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final LibraryEventListener libraries;
  private final LibraryContentsEventListener libraryContents;
  private final RemovedMediaFileSessions sessions;
  private final ScanStopListener scanStops;

  @Builder
  LibraryEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull LibraryEventListener libraries,
      @NonNull LibraryContentsEventListener libraryContents,
      @NonNull RemovedMediaFileSessions sessions,
      @NonNull ScanStopListener scanStops) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.libraries = libraries;
    this.libraryContents = libraryContents;
    this.sessions = sessions;
    this.scanStops = scanStops;
    nats.subscribe(NatsSubject.LIBRARY_EVENTS, this::receive);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onLibraryAdded(LibraryAddedEvent event) {
    var added = LibraryAdded.newBuilder().setLibraryId(event.libraryId().toString());
    publish(LibraryEvent.newBuilder().setLibraryAdded(added));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onLibraryRemoved(LibraryRemovedEvent event) {
    var removed = LibraryRemoved.newBuilder().setLibraryId(event.libraryId().toString());
    publish(LibraryEvent.newBuilder().setLibraryRemoved(removed));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onLibraryStatusChanged(LibraryStatusChangedEvent event) {
    var changed = LibraryStatusChanged.newBuilder().setLibraryId(event.libraryId().toString());
    publish(LibraryEvent.newBuilder().setLibraryStatusChanged(changed));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onLibraryItemChanged(LibraryItemChangedEvent event) {
    switch (event) {
      case LibraryItemAddedEvent added ->
          publish(LibraryEvent.newBuilder().setLibraryItemAdded(itemAdded(added)));
      case LibraryItemUpdatedEvent updated
          when updated.audience() instanceof LibraryItemAudience.EveryProfile ->
          publish(LibraryEvent.newBuilder().setLibraryItemUpdated(itemUpdated(updated)));
      case LibraryItemUpdatedEvent _ -> {
        // A watch-state update concerns one Profile, which this message cannot name.
      }
      case LibraryItemRemovedEvent removed ->
          publish(LibraryEvent.newBuilder().setLibraryItemRemoved(itemRemoved(removed)));
    }
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onLibraryItemCountChanged(LibraryItemCountChangedEvent event) {
    var changed = LibraryItemCountChanged.newBuilder().setLibraryId(event.libraryId().toString());
    publish(LibraryEvent.newBuilder().setLibraryItemCountChanged(changed));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onRecentlyAddedMediaChanged(RecentlyAddedMediaChangedEvent event) {
    var changed =
        RecentlyAddedMediaChanged.newBuilder()
            .setLibraryId(event.libraryId().toString())
            .setItemId(event.itemId().toString())
            .addAllFormerCertifications(messagesOf(event.formerCertifications()));
    publish(LibraryEvent.newBuilder().setRecentlyAddedMediaChanged(changed));
  }

  private void publish(LibraryEvent.Builder event) {
    event.setServerInstanceId(serverInstance.id().toString());
    nats.publish(NatsSubject.LIBRARY_EVENTS, event.build());
  }

  private void receive(LibraryEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case LIBRARY_ADDED ->
          libraries.publishLibraryAdded(id(event.getLibraryAdded().getLibraryId()));
      case LIBRARY_REMOVED -> removeLibrary(id(event.getLibraryRemoved().getLibraryId()));
      case LIBRARY_STATUS_CHANGED ->
          statusChanged(
              new LibraryStatusChangedEvent(id(event.getLibraryStatusChanged().getLibraryId())));
      case LIBRARY_ITEM_ADDED ->
          libraryContents.onItemAdded(itemAdded(event.getLibraryItemAdded()));
      case LIBRARY_ITEM_UPDATED ->
          libraryContents.onItemUpdated(itemUpdated(event.getLibraryItemUpdated()));
      case LIBRARY_ITEM_REMOVED ->
          libraryContents.onItemRemoved(itemRemoved(event.getLibraryItemRemoved()));
      case RECENTLY_ADDED_MEDIA_CHANGED -> {
        var change = event.getRecentlyAddedMediaChanged();
        libraryContents.onRecentlyAddedMediaChanged(
            new RecentlyAddedMediaChangedEvent(
                id(change.getLibraryId()),
                id(change.getItemId()),
                certificationsOf(change.getFormerCertificationsList())));
      }

      case LIBRARY_ITEM_COUNT_CHANGED ->
          libraryContents.onItemCountChanged(
              new LibraryItemCountChangedEvent(
                  id(event.getLibraryItemCountChanged().getLibraryId())));
      case EVENT_NOT_SET -> {
        // A newer server instance published a kind of event that this instance does not know.
      }
    }
  }

  private void statusChanged(LibraryStatusChangedEvent event) {
    libraries.onLibraryStatusChanged(event);
    scanStops.onLibraryStatusChanged(event);
  }

  private void removeLibrary(UUID libraryId) {
    libraries.publishLibraryRemoved(libraryId);
    libraryContents.completeLibrary(libraryId);
    sessions.endWhereMediaFilesNoLongerExist();
  }

  private static LibraryItemAdded itemAdded(LibraryItemAddedEvent event) {
    return LibraryItemAdded.newBuilder()
        .setLibraryId(event.libraryId().toString())
        .setItemId(event.itemId().toString())
        .setKind(kind(event.kind()))
        .build();
  }

  private static LibraryItemAddedEvent itemAdded(LibraryItemAdded item) {
    return LibraryItemAddedEvent.builder()
        .libraryId(id(item.getLibraryId()))
        .itemId(id(item.getItemId()))
        .kind(kind(item.getKind()))
        .build();
  }

  private static LibraryItemUpdated itemUpdated(LibraryItemUpdatedEvent event) {
    return LibraryItemUpdated.newBuilder()
        .setLibraryId(event.libraryId().toString())
        .setItemId(event.itemId().toString())
        .setKind(kind(event.kind()))
        .addAllFormerCertifications(messagesOf(event.formerCertifications()))
        .build();
  }

  private static LibraryItemUpdatedEvent itemUpdated(LibraryItemUpdated item) {
    return LibraryItemUpdatedEvent.builder()
        .libraryId(id(item.getLibraryId()))
        .itemId(id(item.getItemId()))
        .kind(kind(item.getKind()))
        .audience(LibraryItemAudience.everyProfile())
        .formerCertifications(certificationsOf(item.getFormerCertificationsList()))
        .build();
  }

  private static LibraryItemRemoved itemRemoved(LibraryItemRemovedEvent event) {
    return LibraryItemRemoved.newBuilder()
        .setLibraryId(event.libraryId().toString())
        .setItemId(event.itemId().toString())
        .setKind(kind(event.kind()))
        .addAllFormerCertifications(messagesOf(event.formerCertifications()))
        .build();
  }

  private static LibraryItemRemovedEvent itemRemoved(LibraryItemRemoved item) {
    return LibraryItemRemovedEvent.builder()
        .libraryId(id(item.getLibraryId()))
        .itemId(id(item.getItemId()))
        .kind(kind(item.getKind()))
        .formerCertifications(certificationsOf(item.getFormerCertificationsList()))
        .build();
  }

  private static List<Certification> messagesOf(List<ContentRating> certifications) {
    return certifications.stream()
        .map(certification ->
            Certification.newBuilder()
                .setSystem(requireNonNullElse(certification.system(), ""))
                .setValue(requireNonNullElse(certification.value(), ""))
                .setCountry(requireNonNullElse(certification.country(), ""))
                .build())
        .toList();
  }

  private static List<ContentRating> certificationsOf(List<Certification> messages) {
    return messages.stream()
        .map(message ->
            new ContentRating(message.getSystem(), message.getValue(), message.getCountry()))
        .toList();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.library.v1.MediaType kind(MediaType kind) {
    return switch (kind) {
      case MOVIE -> com.streamarr.library.v1.MediaType.MEDIA_TYPE_MOVIE;
      case SERIES -> com.streamarr.library.v1.MediaType.MEDIA_TYPE_SERIES;
      case OTHER -> com.streamarr.library.v1.MediaType.MEDIA_TYPE_OTHER;
    };
  }

  // The client reports a failure to receive a message to its error listener, which logs it.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static MediaType kind(com.streamarr.library.v1.MediaType kind) {
    return switch (kind) {
      case MEDIA_TYPE_MOVIE -> MediaType.MOVIE;
      case MEDIA_TYPE_SERIES -> MediaType.SERIES;
      case MEDIA_TYPE_OTHER -> MediaType.OTHER;
      case MEDIA_TYPE_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalArgumentException("A library item change names no known kind: " + kind);
    };
  }

  private static UUID id(String id) {
    return UUID.fromString(id);
  }
}
