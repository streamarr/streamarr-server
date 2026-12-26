package com.streamarr.server.graphql.subscriptions;

import com.streamarr.identity.v1.Passport;
import com.streamarr.notification.v1.NotificationEvent;
import com.streamarr.notification.v1.NotificationsChanged;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.notification.events.AccountNotificationsChangedEvent;
import java.util.UUID;
import lombok.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Publishes this server instance's committed changes to an Account's Notifications to the other
 * instances through NATS, with a Passport that names the Account, and hands the changes that they
 * publish to this instance's listener.
 */
@Component
@ConditionalOnNats
public class NotificationEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final AccountNotificationsEventListener accountNotifications;

  NotificationEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull AccountNotificationsEventListener accountNotifications) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.accountNotifications = accountNotifications;
    nats.subscribe(NatsSubject.NOTIFICATION_EVENTS, this::receive);
  }

  @EventListener
  public void onAccountNotificationsChanged(AccountNotificationsChangedEvent event) {
    var changed =
        NotificationsChanged.newBuilder()
            .setPassport(Passport.newBuilder().setAccountId(event.accountId().toString()))
            .addAllNotificationIds(event.notificationIds().stream().map(UUID::toString).toList());
    nats.publish(
        NatsSubject.NOTIFICATION_EVENTS,
        NotificationEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setNotificationsChanged(changed)
            .build());
  }

  private void receive(NotificationEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case NOTIFICATIONS_CHANGED ->
          accountNotifications.onAccountNotificationsChanged(
              accountNotificationsChanged(event.getNotificationsChanged()));
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }

  private static AccountNotificationsChangedEvent accountNotificationsChanged(
      NotificationsChanged changed) {
    return new AccountNotificationsChangedEvent(
        UUID.fromString(changed.getPassport().getAccountId()),
        changed.getNotificationIdsList().stream().map(UUID::fromString).toList());
  }
}
