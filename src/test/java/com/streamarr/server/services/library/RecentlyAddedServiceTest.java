package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.config.DevDataInitializer;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.metadata.Review;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCompanyRepository;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeGenreRepository;
import com.streamarr.server.fakes.FakeJpaRepository;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakePersonRepository;
import com.streamarr.server.fakes.FakeRatingRepository;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.ReviewRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("UnitTest")
@DisplayName("Recently Added Service Tests")
class RecentlyAddedServiceTest {
  private static final Instant NOW = Instant.parse("2020-01-01T12:00:00Z");
  private final AuthenticatedIdentity viewer = profileScopedBuilder().build();
  private final FakeMovieRepository movies = new FakeMovieRepository();
  private final FakeSeriesRepository series = new FakeSeriesRepository();
  private final FakeSeasonRepository seasons = new FakeSeasonRepository();
  private final FakeEpisodeRepository episodes = new FakeEpisodeRepository();
  private final Library library =
      LibraryFixtureCreator.buildFakeSeriesLibrary().toBuilder().id(UUID.randomUUID()).build();
  private final Series show =
      series.save(Series.builder().library(library).addedAt(NOW).titleSort("Night").build());
  private final Season season =
      Season.builder().series(show).id(UUID.randomUUID()).seasonNumber(1).build();
  private final RecentlyAddedService shelf =
      RecentlyAddedService.builder()
          .movies(movies)
          .series(series)
          .episodes(episodes)
          .seasons(seasons)
          .authorization(new FakeAuthorizationService(viewer))
          .build();

  @Test
  @DisplayName("Should show only playable movies when added times tie")
  void shouldShowOnlyPlayableMoviesWhenAddedTimesTie() {
    var movieLibrary =
        LibraryFixtureCreator.buildFakeLibrary().toBuilder().id(UUID.randomUUID()).build();
    var first = new UUID(0, 1);
    var second = new UUID(0, 2);
    var last = new UUID(0, 0);
    for (var id : List.of(last, second, first)) {
      var movie =
          Movie.builder()
              .id(id)
              .library(movieLibrary)
              .titleSort(id.equals(last) ? "Zulu" : "Apple")
              .addedAt(NOW)
              .build();
      movie.addFile(MediaFile.builder().filepathUri("file:///" + id).build());
      movies.save(movie);
    }

    movies.save(
        Movie.builder()
            .titleSort("Absent")
            .library(movieLibrary)
            .addedAt(NOW.plusSeconds(1))
            .build());

    var rows = shelf.page(viewer, movieLibrary, firstRows(3)).rows();

    assertThat(rows).extracting(row -> row.item().id()).containsExactly(first, second, last);
    assertThat(rows)
        .allSatisfy(row -> {
          assertThat(row.item().target()).isInstanceOf(Movie.class);
          assertThat(row.item().target().getId()).isEqualTo(row.item().id());
          assertThat(row.item().addedAt()).isEqualTo(NOW);
          assertThat(row.item().episodeCount()).isNull();
        });
  }

  @Test
  @DisplayName("Should target one episode when other arrivals are outside the day")
  void shouldTargetOneEpisodeWhenOtherArrivalsAreOutsideTheDay() {
    var latest = arrival(season, NOW);
    arrival(season, NOW.minus(Duration.ofDays(1)).minusNanos(1000));
    episodes.save(Episode.builder().season(season).addedAt(NOW).build());
    series.save(Series.builder().library(library).titleSort("Empty").build());

    var media = recentlyAddedSeries();

    assertThat(media.id()).isEqualTo(show.getId());
    assertThat(media.addedAt()).isEqualTo(NOW);
    assertThat(media.target()).isEqualTo(latest);
    assertThat(media.episodeCount()).isOne();
  }

  private RecentlyAddedMedia recentlyAddedSeries() {
    var rows = shelf.page(viewer, library, firstRows(5)).rows();
    assertThat(rows).hasSize(1);
    return rows.getFirst().item();
  }

  private Episode arrival(Season parent, Instant time) {
    seasons.save(parent);
    var episode =
        episodes.save(Episode.builder().library(library).season(parent).addedAt(time).build());
    episode.addFile(MediaFile.builder().filepathUri("file:///" + episode.getId()).build());
    return episode;
  }

  @Test
  @DisplayName("Should target the season when two episodes are exactly one day apart")
  void shouldTargetTheSeasonWhenTwoEpisodesAreExactlyOneDayApart() {
    arrival(season, NOW);
    arrival(season, NOW.minus(Duration.ofDays(1)));

    var media = recentlyAddedSeries();

    assertThat(media.id()).isEqualTo(show.getId());
    assertThat(media.target()).isEqualTo(season);
    assertThat(media.episodeCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should target the series when new episodes span seasons")
  void shouldTargetTheSeriesWhenNewEpisodesSpanSeasons() {
    arrival(season, NOW);
    arrival(season, NOW.minusSeconds(1));
    arrival(Season.builder().id(UUID.randomUUID()).seasonNumber(2).series(show).build(), NOW);

    var media = recentlyAddedSeries();

    assertThat(media.id()).isEqualTo(show.getId());
    assertThat(media.target()).isEqualTo(show);
    assertThat(media.episodeCount()).isEqualTo(3);
  }

  @Test
  @DisplayName("Should show both movies with dates when the development library is seeded")
  void shouldShowBothMoviesWithDatesWhenTheDevelopmentLibraryIsSeeded() {
    var libraries = new FakeLibraryRepository();
    var files = new FakeMediaFileRepository();
    var clock = new MutableClock();
    var seed =
        DevDataInitializer.builder()
            .libraryRepository(libraries)
            .movieRepository(movies)
            .personRepository(new FakePersonRepository())
            .companyRepository(new FakeCompanyRepository())
            .genreRepository(new FakeGenreRepository())
            .ratingRepository(new FakeRatingRepository())
            .reviewRepository(new Reviews())
            .mediaFileRepository(files)
            .transactionTemplate(new TransactionTemplate(new FakeTransactionManager()))
            .clock(clock)
            .build();
    seed.seed();
    files.findAll().forEach(file -> movies.findById(file.getMediaId()).orElseThrow().addFile(file));

    var rows = shelf.page(viewer, libraries.findAll().getFirst(), firstRows(2)).rows();

    assertThat(rows)
        .extracting(row -> row.item().target().getTitle())
        .containsExactlyInAnyOrder("Sintel", "Inception");
    assertThat(rows).extracting(row -> row.item().addedAt()).containsOnly(clock.instant());
  }

  private static class Reviews extends FakeJpaRepository<Review> implements ReviewRepository {
    @Override
    public List<Review> findByMovie_Id(UUID movieId) {
      return findAll().stream()
          .filter(review -> review.getMovie().getId().equals(movieId))
          .toList();
    }
  }

  @Test
  @DisplayName("Should use each series’ own day when one page spans distant arrivals")
  void shouldUseEachSeriesOwnDayWhenOnePageSpansDistantArrivals() {
    var lastWeek = NOW.minus(Duration.ofDays(7));
    var earlier =
        series.save(
            Series.builder().library(library).titleSort("Afternoon").addedAt(lastWeek).build());
    var earlierSeason =
        Season.builder().id(UUID.randomUUID()).series(earlier).seasonNumber(1).build();
    arrival(earlierSeason, lastWeek.minus(Duration.ofDays(1)));
    arrival(earlierSeason, lastWeek);
    arrival(season, lastWeek);
    var latest = arrival(season, NOW);

    var rows = shelf.page(viewer, library, firstRows(2)).rows();

    assertThat(rows)
        .extracting(row -> row.item().target().getId())
        .containsExactly(latest.getId(), earlierSeason.getId());
    assertThat(rows).extracting(row -> row.item().episodeCount()).containsExactly(1, 2);
  }

  @Test
  @DisplayName("Should return an empty shelf when no series has a playable episode")
  void shouldReturnAnEmptyShelfWhenNoSeriesHasAPlayableEpisode() {
    show.setAddedAt(null);
    episodes.save(Episode.builder().season(season).addedAt(NOW).build());

    var page = shelf.page(viewer, library, firstRows(1));

    assertThat(page.rows()).isEmpty();
    assertThat(page.hasPreviousPage()).isFalse();
    assertThat(page.hasNextPage()).isFalse();
  }
}
