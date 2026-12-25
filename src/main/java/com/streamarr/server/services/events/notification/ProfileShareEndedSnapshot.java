package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationSnapshot;
import com.streamarr.server.domain.notification.RequestResolution;
import java.util.Optional;
import lombok.NonNull;
import org.springframework.util.StringUtils;

/**
 * What a side was told of a share's end: which side ended it, the names of the Profile and the
 * Household then, and who the recipient was to them. The line is the same whoever ended it.
 */
public record ProfileShareEndedSnapshot(
    @NonNull String profileName,
    @NonNull String householdName,
    @NonNull ProfileShareReader reader,
    @NonNull ProfileShareEndedBy endedBy)
    implements NotificationSnapshot {

  @Override
  public String line(Optional<RequestResolution> resolution) {
    var profile = NotificationLines.profileAsKnownTo(reader, profileName);
    var household = NotificationLines.householdAsKnownTo(reader, householdName);
    return "%s is no longer shared with %s.".formatted(StringUtils.capitalize(profile), household);
  }
}
