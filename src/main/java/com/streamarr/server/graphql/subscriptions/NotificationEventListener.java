package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.notification.ChangedNotification;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.services.events.notification.NotificationRecipientDeletedEvent;
import com.streamarr.server.services.notification.events.AccountNotificationsChangedEvent;
import com.streamarr.server.services.notification.events.NotificationsChangedEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Gathers what one transaction changed and, once it commits, announces to each recipient Account
 * one change with each of its Notifications once (ADR 0063 §Live changes). An Account that the
 * transaction deletes is told nothing.
 */
@Component
@RequiredArgsConstructor
public class NotificationEventListener {

  private final ApplicationEventPublisher events;

  @EventListener
  public void onNotificationsChanged(NotificationsChangedEvent event) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }

    pendingPush().gather(event.notifications());
  }

  @EventListener
  public void onNotificationRecipientDeleted(NotificationRecipientDeletedEvent event) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }

    pendingPush().forget(event.recipient());
  }

  private PendingPush pendingPush() {
    if (TransactionSynchronizationManager.getResource(this) instanceof PendingPush pending) {
      return pending;
    }

    var pending = new PendingPush();
    TransactionSynchronizationManager.bindResource(this, pending);
    TransactionSynchronizationManager.registerSynchronization(pending);
    return pending;
  }

  /**
   * What one transaction changed, bound to it while it runs. A transaction that suspends it for an
   * inner one takes it back when it resumes, so each transaction announces only what it committed.
   */
  private final class PendingPush implements TransactionSynchronization {

    private final List<ChangedNotification> changed = new ArrayList<>();
    private final Set<RecipientReference> deleted = new HashSet<>();

    void gather(List<ChangedNotification> notifications) {
      changed.addAll(notifications);
    }

    void forget(RecipientReference recipient) {
      deleted.add(recipient);
    }

    @Override
    public void suspend() {
      TransactionSynchronizationManager.unbindResource(NotificationEventListener.this);
    }

    @Override
    public void resume() {
      TransactionSynchronizationManager.bindResource(NotificationEventListener.this, this);
    }

    @Override
    public void afterCommit() {
      changed.stream()
          .filter(notification -> !deleted.contains(notification.recipient()))
          .filter(notification ->
              RecipientReference.ACCOUNT_TYPE.equals(notification.recipient().type()))
          .collect(
              Collectors.groupingBy(
                  notification -> notification.recipient().id(),
                  LinkedHashMap::new,
                  Collectors.mapping(
                      ChangedNotification::notificationId,
                      Collectors.toCollection(LinkedHashSet::new))))
          .forEach(this::announce);
    }

    private void announce(UUID accountId, Set<UUID> notificationIds) {
      events.publishEvent(
          new AccountNotificationsChangedEvent(accountId, List.copyOf(notificationIds)));
    }

    @Override
    public void afterCompletion(int status) {
      TransactionSynchronizationManager.unbindResourceIfPossible(NotificationEventListener.this);
    }
  }
}
