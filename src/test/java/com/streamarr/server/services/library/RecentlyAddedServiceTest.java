package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Recently Added Service Tests")
class RecentlyAddedServiceTest {
  private static final Instant NOW = Instant.parse("2020-01-01T12:00:00Z");
  private final AuthenticatedIdentity viewer = profileScopedBuilder().build();
  private final FakeMovieRepository movies = new FakeMovieRepository();
  private final FakeSeriesRepository series = new FakeSeriesRepository();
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

    var cards = shelf.page(viewer, movieLibrary, firstRows(3)).rows();

    assertThat(cards).extracting(row -> row.item().id()).containsExactly(first, second, last);
    assertThat(cards)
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

    var card = card();

    assertThat(card.id()).isEqualTo(show.getId());
    assertThat(card.addedAt()).isEqualTo(NOW);
    assertThat(card.target()).isEqualTo(latest);
    assertThat(card.episodeCount()).isOne();
  }

  private RecentlyAddedCard card() {
    var rows = shelf.page(viewer, library, firstRows(5)).rows();
    assertThat(rows).hasSize(1);
    return rows.getFirst().item();
  }

  private Episode arrival(Season parent, Instant time) {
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

    var card = card();

    assertThat(card.id()).isEqualTo(show.getId());
    assertThat(card.target()).isEqualTo(season);
    assertThat(card.episodeCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should target the series when new episodes span seasons")
  void shouldTargetTheSeriesWhenNewEpisodesSpanSeasons() {
    arrival(season, NOW);
    arrival(season, NOW.minusSeconds(1));
    arrival(Season.builder().id(UUID.randomUUID()).seasonNumber(2).series(show).build(), NOW);

    var card = card();

    assertThat(card.id()).isEqualTo(show.getId());
    assertThat(card.target()).isEqualTo(show);
    assertThat(card.episodeCount()).isEqualTo(3);
  }
}
