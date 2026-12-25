package com.streamarr.server.services.visibility;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.HideEverything;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeTitleCertificationRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Title Visibility Service Tests")
class TitleVisibilityServiceTest {

  private final AuthenticatedIdentity viewer = profileScopedBuilder().build();
  private final FakeAuthorizationService authorization = new FakeAuthorizationService(viewer);
  private final FakeTitleCertificationRepository certifications =
      new FakeTitleCertificationRepository();
  private final TitleVisibilityService service =
      new TitleVisibilityService(authorization, certifications);

  @Test
  @DisplayName("Should allow only titles up to the ceiling when the Profile is restricted")
  void shouldAllowOnlyTitlesUpToCeilingWhenProfileIsRestricted() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));

    assertThat(service.mayLookUp(viewer, titleRated("PG"))).isTrue();
    assertThat(service.mayLookUp(viewer, titleRated("PG-13"))).isFalse();
    assertThat(service.mayLookUp(viewer, titleRated())).isFalse();
  }

  @Test
  @DisplayName("Should answer as for a hidden title when a restricted Profile asks for no title")
  void shouldAnswerAsForHiddenTitleWhenRestrictedProfileAsksForNoTitle() {
    authorization.limitTitlesTo(new RatingCeiling(18, "US"));

    assertThat(service.mayLookUp(viewer, UUID.randomUUID())).isFalse();
  }

  @Test
  @DisplayName("Should allow every title when the Profile is unrestricted")
  void shouldAllowEveryTitleWhenProfileIsUnrestricted() {
    assertThat(service.mayLookUp(viewer, titleRated("NC-17"))).isTrue();
    assertThat(service.mayLookUp(viewer, titleRated())).isTrue();
  }

  @Test
  @DisplayName("Should allow no title when the policy hides everything")
  void shouldAllowNoTitleWhenPolicyHidesEverything() {
    authorization.limitTitlesTo(new HideEverything());

    assertThat(service.mayLookUp(viewer, titleRated("G"))).isFalse();
  }

  @Test
  @DisplayName("Should require a Profile when none is selected")
  void shouldRequireProfileWhenNoneIsSelected() {
    var withoutProfile = accountScopedBuilder().build();
    var titleId = titleRated("G");

    assertThatThrownBy(() -> service.mayLookUp(withoutProfile, titleId))
        .isInstanceOf(ProfileRequiredException.class);
  }

  private UUID titleRated(String... ratings) {
    var titleId = UUID.randomUUID();
    certifications.saveTitle(titleId, ratings);
    return titleId;
  }
}
