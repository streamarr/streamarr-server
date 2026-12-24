package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.graphql.dto.NotificationsChange;
import com.streamarr.server.services.notification.events.AccountNotificationsChangedEvent;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Pushes the change of an Account's Notifications to that Account's operations. It reads nothing:
 * each operation reads on a delivery thread, after the writer has released its database connection.
 */
@Component
@RequiredArgsConstructor
public class AccountNotificationsEventListener {

  private final KeyedSubscriptionBroadcaster<UUID, NotificationsChange>
      notificationsChangeBroadcaster;

  @EventListener
  public void onAccountNotificationsChanged(AccountNotificationsChangedEvent event) {
    notificationsChangeBroadcaster.broadcast(
        event.accountId(), new NotificationsChange(event.notificationIds()));
  }
}
