package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import lombok.Getter;
import org.springframework.stereotype.Component;
import reactor.core.scheduler.Scheduler;

@Getter
@Component
public class LibraryContentsBroadcasters implements NatsFedOperations {

  private final KeyedSubscriptionBroadcaster<UUID, LibraryItemAddedEvent> additions;
  private final KeyedSubscriptionBroadcaster<UUID, LibraryItemUpdatedEvent> updates;
  private final KeyedSubscriptionBroadcaster<UUID, LibraryItemRemovedEvent> removals;
  private final KeyedSubscriptionBroadcaster<UUID, UUID> itemCountChanges;
  private final KeyedSubscriptionBroadcaster<UUID, RecentlyAddedMediaChangedEvent>
      recentlyAddedMediaChanges;

  public LibraryContentsBroadcasters(
      MeterRegistry registry, Scheduler scheduler, SubscriptionProperties properties) {
    recentlyAddedMediaChanges =
        broadcaster("recentlyAddedMediaChanged", registry, scheduler, properties);
    additions = broadcaster("libraryItemAdded", registry, scheduler, properties);
    updates = broadcaster("libraryItemUpdated", registry, scheduler, properties);
    removals = broadcaster("libraryItemRemoved", registry, scheduler, properties);
    itemCountChanges = broadcaster("libraryItemCountChanged", registry, scheduler, properties);
  }

  @Override
  public void endForMissedChanges() {
    additions.endForMissedChanges();
    updates.endForMissedChanges();
    removals.endForMissedChanges();
    recentlyAddedMediaChanges.endForMissedChanges();
    itemCountChanges.endForMissedChanges();
  }

  private static <T> KeyedSubscriptionBroadcaster<UUID, T> broadcaster(
      String field,
      MeterRegistry registry,
      Scheduler scheduler,
      SubscriptionProperties properties) {
    return KeyedSubscriptionBroadcaster.<UUID, T>builder()
        .field(field)
        .meterRegistry(registry)
        .deliveryScheduler(scheduler)
        .operationBuffer(properties.operationBuffer())
        .build();
  }
}
