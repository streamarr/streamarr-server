package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationSnapshot;
import com.streamarr.server.domain.notification.RequestResolution;
import java.util.Optional;
import lombok.NonNull;

/**
 * What a HouseholdAdmin was told of a share request: the Profile's name when it was sent, and the
 * answer once someone answers it, which its resolution writes.
 */
public record ProfileShareRequestedSnapshot(
    @NonNull String profileName, @NonNull Optional<ProfileShareAnswer> answer)
    implements NotificationSnapshot {

  @Override
  public String line(Optional<RequestResolution> resolution) {
    var request =
        "request to share the Profile %s with your Household"
            .formatted(NotificationLines.quoted(profileName));
    return resolution
        .map(resolved ->
            NotificationLines.resolved(
                "The " + request, resolved, answer.map(NotificationLines::answered)))
        .orElse("Review the %s.".formatted(request));
  }
}
