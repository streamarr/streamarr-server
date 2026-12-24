package com.streamarr.server.services.notification.events;

import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/**
 * The Notifications of one Account that one committed transaction made, changed or dismissed, each
 * named once (ADR 0063 §Live changes).
 */
public record AccountNotificationsChangedEvent(
    @NonNull UUID accountId, @NonNull List<UUID> notificationIds) {

  public AccountNotificationsChangedEvent {
    notificationIds = List.copyOf(notificationIds);
  }
}
