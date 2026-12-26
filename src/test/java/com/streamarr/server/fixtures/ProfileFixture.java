package com.streamarr.server.fixtures;

import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileKind;
import java.util.UUID;

public final class ProfileFixture {

  private ProfileFixture() {}

  /** An unrestricted Adult Profile with no PIN. */
  public static Profile.ProfileBuilder<?, ?> defaultProfileBuilder() {
    return Profile.builder().name("Profile-" + UUID.randomUUID()).kind(ProfileKind.ADULT);
  }

  /** A Kid Profile that may watch titles up to age 10. */
  public static Profile.ProfileBuilder<?, ?> kidProfileBuilder() {
    return defaultProfileBuilder().kind(ProfileKind.KID).maximumAllowedRatingAge(10);
  }
}
