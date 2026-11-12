package com.streamarr.server.repositories.notification;

import com.streamarr.server.services.events.notification.DismissalSelector;
import com.streamarr.server.services.events.notification.RecipientReference;
import com.streamarr.server.services.events.notification.ResolveRequestsEvent;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import com.streamarr.server.services.notification.events.ChangedNotification;
import java.util.List;

/**
 * The Notifications module's own table (ADR 0063 §How the server builds it). Every write runs in
 * the caller's transaction, touches no other table, and answers the Notifications it changed.
 */
public interface NotificationRepository {

  /**
   * Makes each recipient's unread news of the kind about the subject, or updates the one it has in
   * place, in one statement. The later event's snapshot and time win; an earlier event that arrives
   * late changes nothing. Two tells at the same moment update one Notification.
   */
  List<ChangedNotification> tellNews(TellNotificationEvent tell);

  /**
   * Makes a waiting request for each recipient, with the subject's expiry the tell carries. A
   * request never updates in place: a recipient who already has the request about the subject gets
   * no second one, and nothing of the first changes.
   */
  List<ChangedNotification> tellRequests(TellNotificationEvent tell);

  /**
   * Settles the subject's unresolved requests of the kind. The resolution's instant, never the time
   * it is handled, is compared with each request's stored expiry: before it, the request takes the
   * resolution; at or after it, the request expired at its expiry. Its time and read state stay.
   */
  List<ChangedNotification> resolve(ResolveRequestsEvent resolution);

  /** Deletes the Notifications the selector selects, for every recipient it names or all. */
  List<ChangedNotification> dismiss(DismissalSelector selector);

  /** Deletes every Notification of the recipient. */
  void deleteOfRecipient(RecipientReference recipient);
}
