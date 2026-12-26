package com.streamarr.server.fixtures;

import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.ProfileShareAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareEndedBy;
import com.streamarr.server.services.events.notification.ProfileShareEndedSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareReader;
import lombok.experimental.UtilityClass;

/** What news about a Profile share told, for the tests that only need some news. */
@UtilityClass
public class ShareNewsFixture {

  private static final String HOUSEHOLD_NAME = "Riverside";

  public static ProfileShareAnsweredSnapshot answeredShare(
      String profileName, ProfileShareAnswer answer) {
    return new ProfileShareAnsweredSnapshot(
        profileName, HOUSEHOLD_NAME, ProfileShareReader.PROFILE_MANAGER, answer);
  }

  public static ProfileShareEndedSnapshot endedShare(
      String profileName, ProfileShareEndedBy endedBy) {
    return new ProfileShareEndedSnapshot(
        profileName, HOUSEHOLD_NAME, ProfileShareReader.PROFILE_MANAGER, endedBy);
  }
}
