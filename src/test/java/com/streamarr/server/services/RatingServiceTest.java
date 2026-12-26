package com.streamarr.server.services;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.metadata.Rating;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeRatingRepository;
import com.streamarr.server.fakes.FakeTitleCertificationRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Rating Service Tests")
class RatingServiceTest {

  private FakeRatingRepository ratingRepository;
  private RatingService ratingService;
  private final AuthenticatedIdentity viewer = profileScopedBuilder().build();
  private final FakeAuthorizationService authorization = new FakeAuthorizationService(viewer);
  private final FakeTitleCertificationRepository titleCertifications =
      new FakeTitleCertificationRepository();

  @BeforeEach
  void setUp() {
    ratingRepository = new FakeRatingRepository();
    ratingService =
        new RatingService(
            ratingRepository, new TitleVisibilityService(authorization, titleCertifications));
  }

  @Test
  @DisplayName("Should save a rating with the given source and value when adding a rating")
  void shouldSaveRatingWithGivenSourceAndValueWhenAddingRating() {
    var added = ratingService.addRating("IMDb", "8.5");

    assertThat(ratingRepository.findById(added.getId()))
        .get()
        .extracting(Rating::getSource, Rating::getValue)
        .containsExactly("IMDb", "8.5");
  }

  @Test
  @DisplayName("Should return the rating when finding a saved rating by its id")
  void shouldReturnRatingWhenFindingSavedRatingById() {
    ratingRepository.save(Rating.builder().source("IMDb").value("8.5").build());
    var saved = ratingRepository.save(Rating.builder().source("TMDB").value("7.5").build());

    assertThat(ratingService.findById(viewer, saved.getId())).containsSame(saved);
  }

  @Test
  @DisplayName("Should return empty when finding a rating that does not exist")
  void shouldReturnEmptyWhenFindingRatingThatDoesNotExist() {
    ratingRepository.save(Rating.builder().source("IMDb").value("8.5").build());

    assertThat(ratingService.findById(viewer, UUID.randomUUID())).isEmpty();
  }

  @Test
  @DisplayName("Should return only ratings of visible movies when the Profile is restricted")
  void shouldReturnOnlyRatingsOfVisibleMoviesWhenProfileIsRestricted() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var visible = ratingRepository.save(ratingOf(movieRated("PG")));
    var hidden = ratingRepository.save(ratingOf(movieRated("PG-13")));
    var ofNoMovie = ratingRepository.save(Rating.builder().source("IMDb").value("8.5").build());

    assertThat(ratingService.findById(viewer, visible.getId())).containsSame(visible);
    assertThat(ratingService.findById(viewer, ofNoMovie.getId())).containsSame(ofNoMovie);
    assertThat(ratingService.findById(viewer, hidden.getId())).isEmpty();
  }

  @Test
  @DisplayName("Should read as many certifications as for a hidden movie when the id is unknown")
  void shouldReadAsManyCertificationsAsForHiddenMovieWhenIdIsUnknown() {
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var hidden = ratingRepository.save(ratingOf(movieRated("PG-13")));

    ratingService.findById(viewer, hidden.getId());
    assertThat(titleCertifications.getReadCount()).isEqualTo(1);

    ratingService.findById(viewer, UUID.randomUUID());
    assertThat(titleCertifications.getReadCount()).isEqualTo(2);
  }

  private Movie movieRated(String contentRating) {
    var movie = Movie.builder().id(UUID.randomUUID()).title("Movie").build();
    titleCertifications.saveTitle(movie.getId(), contentRating);
    return movie;
  }

  private static Rating ratingOf(Movie movie) {
    return Rating.builder().movie(movie).source("IMDb").value("8.5").build();
  }
}
