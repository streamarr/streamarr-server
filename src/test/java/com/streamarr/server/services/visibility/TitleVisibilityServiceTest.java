package com.streamarr.server.services.visibility;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.HideEverything;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeTitleCertificationRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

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
  @DisplayName("Should tell of a change when the Profile sees the title before or after it")
  void shouldTellOfChangeWhenProfileSeesTitleBeforeOrAfterIt() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var deleted = UUID.randomUUID();

    assertThat(service.mayLearnOfChange(viewer, titleRated("R"), rated("PG"))).isTrue();
    assertThat(service.mayLearnOfChange(viewer, titleRated("PG"), rated("R"))).isTrue();
    assertThat(service.mayLearnOfChange(viewer, deleted, rated("PG"))).isTrue();
  }

  @Test
  @DisplayName("Should keep a change from a Profile when the title is hidden before and after it")
  void shouldKeepChangeFromProfileWhenTitleIsHiddenBeforeAndAfterIt() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var deleted = UUID.randomUUID();

    assertThat(service.mayLearnOfChange(viewer, titleRated("R"), rated("R"))).isFalse();
    assertThat(service.mayLearnOfChange(viewer, titleRated(), List.of())).isFalse();
    assertThat(service.mayLearnOfChange(viewer, deleted, rated("R"))).isFalse();
    assertThat(service.mayLearnOfChange(viewer, deleted, List.of())).isFalse();
  }

  @Test
  @DisplayName("Should tell of every change when the Profile is unrestricted")
  void shouldTellOfEveryChangeWhenProfileIsUnrestricted() {
    assertThat(service.mayLearnOfChange(viewer, UUID.randomUUID(), List.of())).isTrue();
  }

  @Test
  @DisplayName("Should keep only the titles up to the ceiling when several are asked for")
  void shouldKeepOnlyTitlesUpToCeilingWhenSeveralAreAskedFor() {
    var visible = titleRated("PG");
    var titles = Set.of(visible, titleRated("R"), titleRated(), UUID.randomUUID());

    assertThat(service.visibleTitles(viewer, titles)).isEqualTo(titles);

    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    assertThat(service.visibleTitles(viewer, titles)).containsExactly(visible);

    authorization.limitTitlesTo(new HideEverything());
    assertThat(service.visibleTitles(viewer, titles)).isEmpty();
  }

  @Test
  @DisplayName("Should require a Profile when none is selected")
  void shouldRequireProfileWhenNoneIsSelected() {
    var withoutProfile = accountScopedBuilder().build();
    var titleId = titleRated("G");

    assertThatThrownBy(() -> service.mayLookUp(withoutProfile, titleId))
        .isInstanceOf(ProfileRequiredException.class);
  }

  @Test
  @DisplayName("Should let a Profile start only the files of titles that it sees")
  void shouldLetProfileStartOnlyFilesOfTitlesThatItSees() {
    var visible = MediaFile.builder().mediaId(titleRated("PG")).build();
    var hidden = MediaFile.builder().mediaId(titleRated("R")).build();
    var unmatched = MediaFile.builder().build();

    assertThat(List.of(visible, hidden, unmatched)).allMatch(this::mayStart);

    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    assertThat(List.of(visible, hidden, unmatched))
        .filteredOn(this::mayStart)
        .containsExactly(visible);
  }

  private boolean mayStart(MediaFile file) {
    return service
        .findStartableFile(viewer, UUID.randomUUID(), _ -> Optional.of(file))
        .filter(file::equals)
        .isPresent();
  }

  @Test
  @DisplayName("Should read as many certifications as for a hidden title when no file has the id")
  void shouldReadAsManyCertificationsAsForHiddenTitleWhenNoFileHasId() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var hidden = MediaFile.builder().mediaId(titleRated("R")).build();

    var unmatched = MediaFile.builder().build();
    var found = List.of(Optional.of(hidden), Optional.of(unmatched), Optional.<MediaFile>empty());

    for (var file : found) {
      var before = certifications.getReadCount();
      assertThat(service.findStartableFile(viewer, UUID.randomUUID(), _ -> file)).isEmpty();
      assertThat(certifications.getReadCount()).isEqualTo(before + 1);
    }
  }

  @Test
  @DisplayName("Should show every title in a view that needs no Profile when none is selected")
  void shouldShowEveryTitleInViewThatNeedsNoProfileWhenNoneIsSelected() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var titles = Set.of(titleRated("R"));
    var withoutProfile = accountScopedBuilder().build();

    assertThat(service.visibleTitlesIfProfileSelected(withoutProfile, titles)).isEqualTo(titles);
    assertThat(service.visibleTitlesIfProfileSelected(viewer, titles)).isEmpty();
  }

  @Test
  @DisplayName("Should decide nothing when the certifications of a title cannot be read")
  void shouldDecideNothingWhenCertificationsOfTitleCannotBeRead() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var withoutDatabase =
        new TitleVisibilityService(
            authorization,
            _ -> {
              throw new DataAccessResourceFailureException("Closed");
            });
    var titleId = UUID.randomUUID();

    assertThatThrownBy(() -> withoutDatabase.mayLookUp(viewer, titleId))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  private static List<ContentRating> rated(String rating) {
    return List.of(new ContentRating("MPAA", rating, "US"));
  }

  private UUID titleRated(String... ratings) {
    var titleId = UUID.randomUUID();
    certifications.saveTitle(titleId, ratings);
    return titleId;
  }
}
