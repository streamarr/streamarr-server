package com.streamarr.server.services;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.metadata.Company;
import com.streamarr.server.domain.metadata.Genre;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.PersonRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.metadata.MetadataResult;
import jakarta.persistence.EntityManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Metadata Refresh Ordering Integration Tests")
class MetadataRefreshOrderingIT extends AbstractIntegrationTest {

  @Autowired private ArtworkRequestService artworkRequestService;
  @Autowired private MovieService movieService;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesService seriesService;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private PersonRepository personRepository;
  @Autowired private EntityManager entityManager;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private TransactionTemplate transactions;

  @Test
  @DisplayName(
      "Should persist movie cast and directors in billing order when metadata is refreshed")
  void shouldPersistMovieCastAndDirectorsInBillingOrderWhenMetadataIsRefreshed() {
    var sourceSuffix = UUID.randomUUID();
    var firstActor =
        savePerson(
            Person.builder()
                .name("First Billed Actor")
                .sourceId("z-first-actor-" + sourceSuffix)
                .build());
    var secondActor =
        savePerson(
            Person.builder()
                .name("Second Billed Actor")
                .sourceId("a-second-actor-" + sourceSuffix)
                .build());
    var firstDirector =
        savePerson(
            Person.builder()
                .name("First Billed Director")
                .sourceId("z-first-director-" + sourceSuffix)
                .build());
    var secondDirector =
        savePerson(
            Person.builder()
                .name("Second Billed Director")
                .sourceId("a-second-director-" + sourceSuffix)
                .build());
    var library = libraryRepository.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movieRepository.saveAndFlush(
            Movie.builder()
                .title("Refresh Ordering Movie")
                .library(library)
                .cast(List.of(secondActor, firstActor))
                .directors(List.of(secondDirector, firstDirector))
                .build());
    var fresh =
        Movie.builder()
            .title(movie.getTitle())
            .cast(List.of(snapshot(firstActor), snapshot(secondActor)))
            .directors(List.of(snapshot(firstDirector), snapshot(secondDirector)))
            .build();

    try (var artworkRun = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      movieService.refreshMovieMetadata(
          movie, new MetadataResult<>(fresh, List.of(), Map.of(), Map.of()), artworkRun);
    }

    entityManager.clear();

    assertThat(movieService.findCast(movie.getId()))
        .extracting(Person::getName)
        .containsExactly("First Billed Actor", "Second Billed Actor");
    assertThat(movieService.findDirectors(movie.getId()))
        .extracting(Person::getName)
        .containsExactly("First Billed Director", "Second Billed Director");
  }

  @Test
  @DisplayName(
      "Should persist series cast and directors in billing order when metadata is refreshed")
  void shouldPersistSeriesCastAndDirectorsInBillingOrderWhenMetadataIsRefreshed() {
    var sourceSuffix = UUID.randomUUID();
    var firstActor =
        savePerson(
            Person.builder()
                .name("First Billed Series Actor")
                .sourceId("z-first-series-actor-" + sourceSuffix)
                .build());
    var secondActor =
        savePerson(
            Person.builder()
                .name("Second Billed Series Actor")
                .sourceId("a-second-series-actor-" + sourceSuffix)
                .build());
    var firstDirector =
        savePerson(
            Person.builder()
                .name("First Billed Series Director")
                .sourceId("z-first-series-director-" + sourceSuffix)
                .build());
    var secondDirector =
        savePerson(
            Person.builder()
                .name("Second Billed Series Director")
                .sourceId("a-second-series-director-" + sourceSuffix)
                .build());
    var library = libraryRepository.save(LibraryFixtureCreator.buildFakeLibrary());
    var series =
        seriesRepository.saveAndFlush(
            Series.builder()
                .title("Refresh Ordering Series")
                .library(library)
                .cast(List.of(secondActor, firstActor))
                .directors(List.of(secondDirector, firstDirector))
                .build());
    var fresh =
        Series.builder()
            .title(series.getTitle())
            .cast(List.of(snapshot(firstActor), snapshot(secondActor)))
            .directors(List.of(snapshot(firstDirector), snapshot(secondDirector)))
            .build();

    try (var artworkRun = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      seriesService.refreshSeriesMetadata(
          series, new MetadataResult<>(fresh, List.of(), Map.of(), Map.of()), artworkRun);
    }

    entityManager.clear();

    assertThat(seriesService.findCast(series.getId()))
        .extracting(Person::getName)
        .containsExactly("First Billed Series Actor", "Second Billed Series Actor");
    assertThat(seriesService.findDirectors(series.getId()))
        .extracting(Person::getName)
        .containsExactly("First Billed Series Director", "Second Billed Series Director");
  }

  @Test
  @DisplayName("Should remove movie people when refreshed metadata has no cast or directors")
  void shouldRemoveMoviePeopleWhenRefreshedMetadataHasNoCastOrDirectors() {
    var sourceSuffix = UUID.randomUUID();
    var actor =
        savePerson(
            Person.builder()
                .name("Removed Movie Actor")
                .sourceId("removed-movie-actor-" + sourceSuffix)
                .build());
    var director =
        savePerson(
            Person.builder()
                .name("Removed Movie Director")
                .sourceId("removed-movie-director-" + sourceSuffix)
                .build());
    var library = libraryRepository.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movieRepository.saveAndFlush(
            Movie.builder()
                .title("Refresh Empty Movie People")
                .library(library)
                .cast(List.of(actor))
                .directors(List.of(director))
                .build());
    var fresh =
        Movie.builder().title(movie.getTitle()).cast(List.of()).directors(List.of()).build();

    try (var artworkRun = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      movieService.refreshMovieMetadata(
          movie, new MetadataResult<>(fresh, List.of(), Map.of(), Map.of()), artworkRun);
    }

    entityManager.clear();

    assertThat(movieService.findCast(movie.getId())).isEmpty();
    assertThat(movieService.findDirectors(movie.getId())).isEmpty();
  }

  @Test
  @DisplayName("Should remove series people when refreshed metadata has no cast or directors")
  void shouldRemoveSeriesPeopleWhenRefreshedMetadataHasNoCastOrDirectors() {
    var sourceSuffix = UUID.randomUUID();
    var actor =
        savePerson(
            Person.builder()
                .name("Removed Series Actor")
                .sourceId("removed-series-actor-" + sourceSuffix)
                .build());
    var director =
        savePerson(
            Person.builder()
                .name("Removed Series Director")
                .sourceId("removed-series-director-" + sourceSuffix)
                .build());
    var library = libraryRepository.save(LibraryFixtureCreator.buildFakeLibrary());
    var series =
        seriesRepository.saveAndFlush(
            Series.builder()
                .title("Refresh Empty Series People")
                .library(library)
                .cast(List.of(actor))
                .directors(List.of(director))
                .build());
    var fresh =
        Series.builder().title(series.getTitle()).cast(List.of()).directors(List.of()).build();

    try (var artworkRun = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      seriesService.refreshSeriesMetadata(
          series, new MetadataResult<>(fresh, List.of(), Map.of(), Map.of()), artworkRun);
    }

    entityManager.clear();

    assertThat(seriesService.findCast(series.getId())).isEmpty();
    assertThat(seriesService.findDirectors(series.getId())).isEmpty();
  }

  private Person savePerson(Person person) {
    return personRepository.save(person);
  }

  private static Person snapshot(Person person) {
    return Person.builder().name(person.getName()).sourceId(person.getSourceId()).build();
  }

  @Test
  @DisplayName(
      "Should refresh movie metadata without rewriting credits when another transaction reads them")
  void shouldRefreshMovieMetadataWithoutRewritingCreditsWhenAnotherTransactionReadsThem()
      throws SQLException {
    var library =
        libraryRepository.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder().type(MediaType.MOVIE).build());
    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      var movie =
          movieRepository.saveAndFlush(Movie.builder().library(library).title("Arrival").build());
      var fresh = Movie.builder().title("Arrival").build();
      credits().copyTo(fresh);
      var metadata = MetadataFixture.<Movie>metadataResultBuilder().entity(fresh).build();
      movieService.refreshMovieMetadata(movie, metadata, run);
      fresh.setSummary("Revised");

      withCreditReader(
          MediaType.MOVIE, () -> movieService.refreshMovieMetadata(movie, metadata, run));

      assertThat(movieRepository.findById(movie.getId()).orElseThrow().getSummary())
          .isEqualTo("Revised");
      assertThat(movieService.findCast(movie.getId()))
          .extracting(Person::getName)
          .containsExactly("Ari");
      assertThat(movieService.findDirectors(movie.getId()))
          .extracting(Person::getName)
          .containsExactly("Bo");
      assertThat(movieService.findGenres(movie.getId()))
          .extracting(Genre::getName)
          .containsExactly("Crime");
      assertThat(movieService.findStudios(movie.getId()))
          .extracting(Company::getName)
          .containsExactly("Snow");
    }
  }

  @Test
  @DisplayName(
      "Should refresh series metadata without rewriting credits when another transaction reads them")
  void shouldRefreshSeriesMetadataWithoutRewritingCreditsWhenAnotherTransactionReadsThem()
      throws SQLException {
    var library =
        libraryRepository.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder().type(MediaType.SERIES).build());
    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      var show =
          seriesRepository.saveAndFlush(Series.builder().library(library).title("Arrival").build());
      var fresh = Series.builder().title("Arrival").build();
      credits().copyTo(fresh);
      var metadata = MetadataFixture.<Series>metadataResultBuilder().entity(fresh).build();
      seriesService.refreshSeriesMetadata(show, metadata, run);
      fresh.setSummary("Revised");

      withCreditReader(
          MediaType.SERIES, () -> seriesService.refreshSeriesMetadata(show, metadata, run));

      assertThat(seriesRepository.findById(show.getId()).orElseThrow().getSummary())
          .isEqualTo("Revised");
      assertThat(seriesService.findCast(show.getId()))
          .extracting(Person::getName)
          .containsExactly("Ari");
      assertThat(seriesService.findDirectors(show.getId()))
          .extracting(Person::getName)
          .containsExactly("Bo");
      assertThat(seriesService.findGenres(show.getId()))
          .extracting(Genre::getName)
          .containsExactly("Crime");
      assertThat(seriesService.findStudios(show.getId()))
          .extracting(Company::getName)
          .containsExactly("Snow");
    }
  }

  private static MediaTitleCredits credits() {
    var source = UUID.randomUUID().toString();
    return MediaTitleCredits.builder()
        .cast(List.of(Person.builder().name("Ari").sourceId("actor-" + source).build()))
        .directors(List.of(Person.builder().name("Bo").sourceId("director-" + source).build()))
        .genres(Set.of(Genre.builder().name("Crime").sourceId("genre-" + source).build()))
        .studios(Set.of(Company.builder().name("Snow").sourceId("studio-" + source).build()))
        .build();
  }

  private void withCreditReader(MediaType type, Runnable refresh) throws SQLException {
    try (var reader = dataSource.getConnection();
        var lock = reader.createStatement()) {
      reader.setAutoCommit(false);
      lock.execute(
          type == MediaType.MOVIE
              ? "LOCK TABLE movie_person, movie_director, movie_genre, movie_company IN SHARE MODE"
              : "LOCK TABLE series_person, series_director, series_genre, series_company IN SHARE MODE");
      try {
        transactions.executeWithoutResult(_ -> {
          jdbc.execute("SET LOCAL lock_timeout = '1s'");
          refresh.run();
        });
      } finally {
        reader.rollback();
      }
    }
  }
}
