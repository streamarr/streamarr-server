package com.streamarr.server.domain.visibility;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.HideEverything;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Content Visibility Policy Tests")
class ContentVisibilityPolicyTest {

  private static final int OLDEST_AGE = 18;

  @ParameterizedTest(name = "{0} from age {1}")
  @CsvSource({
    "G, 0",
    "TV-G, 0",
    "TV-Y, 0",
    "TV-Y7, 7",
    "TV-Y7-FV, 7",
    "PG, 10",
    "TV-PG, 10",
    "PG-13, 13",
    "TV-14, 14",
    "R, 17",
    "TV-MA, 17",
    "NC-17, 18"
  })
  @DisplayName("Should show a US rating when the ceiling reaches its age")
  void shouldShowUsRatingWhenCeilingReachesItsAge(String rating, int age) {
    var title = List.of(us(rating));

    assertThat(ceiling(age).shows(title)).isTrue();
    assertThat(ceiling(OLDEST_AGE).shows(title)).isTrue();
    if (age > 0) {
      assertThat(ceiling(age - 1).shows(title)).isFalse();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("certificationsWithoutAge")
  @DisplayName("Should hide a title when no certification has a known age")
  void shouldHideTitleWhenNoCertificationHasKnownAge(List<ContentRating> certifications) {
    assertThat(ceiling(OLDEST_AGE).shows(certifications)).isFalse();
  }

  static List<List<ContentRating>> certificationsWithoutAge() {
    return List.of(
        List.of(),
        List.of(us("NR")),
        List.of(us("Unrated")),
        List.of(us("")),
        List.of(us("pg")),
        List.of(us(null)),
        List.of(new ContentRating("MPAA", "PG", null)),
        List.of(new ContentRating("BBFC", "PG", "GB")),
        List.of(new ContentRating(null, null, null)));
  }

  @Test
  @DisplayName("Should use the US certification when the Household's region has no mapped one")
  void shouldUseUsCertificationWhenHouseholdRegionHasNoMappedOne() {
    var certifications = List.of(new ContentRating("BBFC", "18", "GB"), us("PG"));

    assertThat(new RatingCeiling(10, "US").shows(certifications)).isTrue();
    assertThat(new RatingCeiling(10, "GB").shows(certifications)).isTrue();
    assertThat(new RatingCeiling(9, "GB").shows(certifications)).isFalse();
  }

  @Test
  @DisplayName("Should use the highest age when one region has several certifications")
  void shouldUseHighestAgeWhenOneRegionHasSeveralCertifications() {
    var certifications = List.of(us("PG"), us("R"), us("NR"));

    assertThat(ceiling(16).shows(certifications)).isFalse();
    assertThat(ceiling(17).shows(certifications)).isTrue();
  }

  @Test
  @DisplayName("Should show every title when the policy is unrestricted")
  void shouldShowEveryTitleWhenPolicyIsUnrestricted() {
    assertThat(new Unrestricted().shows(List.of())).isTrue();
    assertThat(new Unrestricted().shows(List.of(us("NC-17")))).isTrue();
  }

  @Test
  @DisplayName("Should hide even a G title when the policy hides everything")
  void shouldHideEvenGTitleWhenPolicyHidesEverything() {
    assertThat(new HideEverything().shows(List.of(us("G")))).isFalse();
  }

  private static RatingCeiling ceiling(int age) {
    return new RatingCeiling(age, "US");
  }

  private static ContentRating us(String value) {
    return new ContentRating("MPAA", value, "US");
  }
}
