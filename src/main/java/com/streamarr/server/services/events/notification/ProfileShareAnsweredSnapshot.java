package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationSnapshot;
import com.streamarr.server.domain.notification.RequestResolution;
import java.util.Optional;
import lombok.NonNull;
import org.springframework.util.StringUtils;

/**
 * What the Profile's side was told of an answer: the names of the Profile and the Household when it
 * was answered, and who the recipient was to the Profile.
 */
public record ProfileShareAnsweredSnapshot(
    @NonNull String profileName,
    @NonNull String householdName,
    @NonNull ProfileShareReader reader,
    @NonNull ProfileShareAnswer answer)
    implements NotificationSnapshot {

  @Override
  public String line(Optional<RequestResolution> resolution) {
    var profile = NotificationLines.profileAsKnownTo(reader, profileName);
    var household = NotificationLines.householdAsKnownTo(reader, householdName);
    return switch (answer) {
      case ACCEPTED ->
          "%s is now shared with %s.".formatted(StringUtils.capitalize(profile), household);
      case REJECTED ->
          "The request to share %s with %s was declined.".formatted(profile, household);
    };
  }
}
