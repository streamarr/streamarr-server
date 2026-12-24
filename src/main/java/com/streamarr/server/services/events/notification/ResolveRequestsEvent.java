package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationForm;
import com.streamarr.server.domain.notification.NotificationKind;
import com.streamarr.server.domain.notification.RequestAnswer;
import com.streamarr.server.domain.notification.RequestResolution;
import com.streamarr.server.domain.notification.RequestSettlement;
import com.streamarr.server.domain.notification.SubjectReference;
import java.time.Instant;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * Settles every unresolved request of a kind about a subject, for every recipient at once (ADR 0063
 * §Requests and news). Published inside the transaction that changes the subject, with the instant
 * it records there and checks the expiry against. A decision carries its answer.
 */
@Builder
public record ResolveRequestsEvent(
    @NonNull NotificationKind kind,
    @NonNull SubjectReference subject,
    @NonNull RequestResolution resolution,
    @NonNull Optional<RequestAnswer> answer,
    @NonNull Instant at)
    implements RequestSettlement {

  /**
   * @throws IllegalArgumentException when the kind is news, when the subject is not of the kind's
   *     type, or when a resolution other than a decision carries an answer
   */
  public ResolveRequestsEvent {
    if (kind.form() != NotificationForm.REQUEST) {
      throw new IllegalArgumentException(
          "A %s Notification is news, which never resolves".formatted(kind.name()));
    }

    kind.requireAbout(subject);
    if (answer.isPresent() && resolution != RequestResolution.DECIDED) {
      throw new IllegalArgumentException(
          "Only a decision carries an answer, not a %s resolution".formatted(resolution));
    }
  }

  /** Leaves the answer empty unless the resolution names one. */
  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class ResolveRequestsEventBuilder {
    private Optional<RequestAnswer> answer = Optional.empty();
  }
}
