package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationForm;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/**
 * Tells the recipients what happened to a subject (ADR 0063 §How the server builds it), inside the
 * publisher's transaction. The publisher chose the recipients, without the Account that acted. A
 * request carries its subject's expiry, so it stops waiting even if its resolution is missed.
 */
@Builder
public record TellNotificationEvent(
    @NonNull NotificationKind kind,
    @NonNull SubjectReference subject,
    @NonNull Set<RecipientReference> recipients,
    @NonNull NotificationSnapshot snapshot,
    @NonNull Instant at,
    @NonNull Optional<Instant> subjectExpiresAt) {

  /**
   * @throws IllegalArgumentException when the subject or the snapshot is not of the kind's type, or
   *     when news carries an expiry
   */
  public TellNotificationEvent {
    kind.requireAbout(subject);
    kind.requireSnapshot(snapshot);
    if (kind.form() == NotificationForm.NEWS && subjectExpiresAt.isPresent()) {
      throw new IllegalArgumentException(
          "A %s Notification is news, which has no expiry".formatted(kind.name()));
    }

    recipients = Set.copyOf(recipients);
  }

  /** Leaves the subject's expiry empty unless the tell names one. */
  public static class TellNotificationEventBuilder {
    private Optional<Instant> subjectExpiresAt = Optional.empty();
  }
}
