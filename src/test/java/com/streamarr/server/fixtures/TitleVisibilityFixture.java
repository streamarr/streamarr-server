package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;

import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeTitleCertificationRepository;
import com.streamarr.server.services.visibility.TitleVisibilityService;

public final class TitleVisibilityFixture {

  private TitleVisibilityFixture() {}

  /** Lets every Profile look up every title. */
  public static TitleVisibilityService everyTitleVisible() {
    return new TitleVisibilityService(
        new FakeAuthorizationService(profileScopedBuilder().build()),
        new FakeTitleCertificationRepository());
  }
}
