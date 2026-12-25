package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.streamarr.server.graphql.dto.KeyedEdge;
import com.streamarr.server.graphql.dto.KeyedPlacement;
import com.streamarr.server.graphql.dto.NotificationsChangeDetails;
import com.streamarr.server.graphql.dto.RemovedFromList;
import com.streamarr.server.services.notification.NotificationService;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;

/**
 * The fields of a Notifications change, each read on a delivery thread when the change reaches its
 * operation, the placements together. A read that fails nulls its own field and reports an error at
 * its path, so the operation goes on to the next change.
 */
@DgsComponent
@RequiredArgsConstructor
public class NotificationsChangeFieldResolver {

  private final NotificationService notificationService;
  private final NotificationResolver notificationResolver;

  @DgsData(parentType = "NotificationsChange", field = "unreadNotificationCount")
  public Integer unreadNotificationCount(DataFetchingEnvironment dfe) {
    NotificationsChangeDetails change = dfe.getSource();
    return notificationService.unreadCountAfterChange(change.reader());
  }

  @DgsData(parentType = "NotificationsChange", field = "notifications")
  public List<KeyedPlacement> placements(DataFetchingEnvironment dfe) {
    NotificationsChangeDetails change = dfe.getSource();
    var reader = change.reader();
    var rows =
        notificationService.changedNotifications(reader, Set.copyOf(change.notificationIds()));
    return change.notificationIds().stream()
        .map(id ->
            Optional.ofNullable(rows.get(id))
                .<KeyedPlacement>map(row -> notificationResolver.edgeOf(reader.accountId(), row))
                .orElseGet(() -> new RemovedFromList(id)))
        .toList();
  }

  @DgsTypeResolver(name = "NotificationPlacement")
  public String placementType(KeyedPlacement placement) {
    return switch (placement) {
      case KeyedEdge<?> _ -> "NotificationEdge";
      case RemovedFromList _ -> "RemovedFromList";
    };
  }
}
