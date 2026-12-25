package com.streamarr.server.fixtures;

import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.ProfileShareAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareEndedBy;
import com.streamarr.server.services.events.notification.ProfileShareEndedSnapshot;
import lombok.experimental.UtilityClass;

/** What news about a Profile share told, for the tests that only need some news. */
@UtilityClass
public class ShareNewsFixture {

  public static ProfileShareAnsweredSnapshot answeredShare(
      String profileName, ProfileShareAnswer answer) {
    return new ProfileShareAnsweredSnapshot(profileName, answer);
  }

  public static ProfileShareEndedSnapshot endedShare(
      String profileName, ProfileShareEndedBy endedBy) {
    return new ProfileShareEndedSnapshot(profileName, endedBy);
  }
}
