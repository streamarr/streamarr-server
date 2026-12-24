package com.streamarr.server.graphql.dataloaders;

import com.netflix.graphql.dgs.DgsDataLoader;
import com.streamarr.server.domain.notification.StoredNotification;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.services.notification.NotificationService;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.dataloader.MappedBatchLoader;

/** Reads the Notifications of one change together, each at its place in its reader's list. */
@DgsDataLoader(name = ChangedNotificationDataLoader.NAME)
@RequiredArgsConstructor
public class ChangedNotificationDataLoader
    implements MappedBatchLoader<ReaderLoaderKey<UUID>, Row<StoredNotification>> {

  public static final String NAME = "changedNotification";

  private final NotificationService notificationService;

  @Override
  public CompletionStage<Map<ReaderLoaderKey<UUID>, Row<StoredNotification>>> load(
      Set<ReaderLoaderKey<UUID>> keys) {
    return CompletableFuture.completedFuture(
        ReaderLoaderKey.loadByReader(
            keys, notificationService::changedNotifications, Function.identity()));
  }
}
