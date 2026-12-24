package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.DeletedItemAddedTime;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.repositories.DeletedItemAddedTimeRepository;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.AddedTimes;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.SeasonWithEpisodesRequest;
import com.streamarr.server.services.SeriesService;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.metadata.series.SeasonDetails;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.PostgresLockTestSupport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Arrival Transaction Tests")
class ArrivalTransactionsIT extends AbstractIntegrationTest {
  @Autowired private LibraryRepository libraries;
  @Autowired private LibraryManagementService management;
  @Autowired private AuthTestSupport auth;
  @Autowired private SeriesRepository series;
  @Autowired private SeasonRepository seasons;
  @Autowired private EpisodeRepository episodes;
  @Autowired private MediaFileRepository files;
  @Autowired private EpisodeArrivals arrivals;
  @Autowired private TransactionTemplate transactions;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DeletedItemAddedTimeRepository deletedItemAddedTimes;
  @Autowired private MovieService movieService;
  @Autowired private MovieRepository movies;
  @Autowired private SeriesService seriesService;
  @Autowired private ArtworkRequestService artwork;
  @Autowired private OrphanedMediaFileCleanupService cleanup;

  @Test
  @DisplayName("Should keep the newest date when episodes arrive concurrently")
  void shouldKeepTheNewestDateWhenEpisodesArriveConcurrently() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var show = series.saveAndFlush(Series.builder().library(library).title("Night").build());
    var season =
        seasons.saveAndFlush(
            Season.builder().library(library).series(show).seasonNumber(1).build());
    var first =
        episodes.saveAndFlush(
            Episode.builder().season(season).library(library).episodeNumber(1).build());
    var second =
        episodes.saveAndFlush(
            Episode.builder().season(season).library(library).episodeNumber(2).build());
    var latest = Instant.parse("2020-06-01T12:00:00Z");
    var newer = file(library, latest);
    var older = file(library, latest.minusSeconds(1));

    try (var writer =
        transactions.execute(status -> {
          arrivals.attach(first.getId(), newer, null);
          episodes.flush();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(() -> arrivals.attach(second.getId(), older, null)));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      writer.await(Duration.ofSeconds(10));
    }

    assertThat(episodes.findById(second.getId()).orElseThrow().getAddedAt())
        .isEqualTo(latest.minusSeconds(1));
    assertThat(seasons.findById(season.getId()).orElseThrow().getAddedAt()).isEqualTo(latest);
    assertThat(series.findById(show.getId()).orElseThrow().getAddedAt()).isEqualTo(latest);
  }

  private MediaFile file(Library library, Instant modified) {
    return file(library, modified, "episode.mkv");
  }

  private MediaFile file(Library library, Instant modified, String filename) {
    var file =
        files.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.UNMATCHED)
                .filename(filename)
                .filepathUri(
                    "file:///library/" + UUID.randomUUID() + "/" + filename.replace(" ", "%20"))
                .build());
    file.setModifiedAt(modified);
    return file;
  }

  @Test
  @DisplayName("Should only purge expired added times when the first-scan period is closed")
  void shouldOnlyPurgeExpiredAddedTimesWhenTheFirstScanPeriodIsClosed() {
    var clock = new MutableClock();
    var complete =
        libraries.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder()
                .firstScanPeriod(FirstScanPeriod.CLOSED)
                .build());
    var scanning = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var boundary = clock.instant().minus(Duration.ofDays(1));
    var expired = boundary.minusNanos(1000);
    var old = new DeletedItemAddedTime.Key(complete.getId(), "42");
    var pending = new DeletedItemAddedTime.Key(scanning.getId(), "42");
    var recent = new DeletedItemAddedTime.Key(complete.getId(), "43");
    transactions.executeWithoutResult(status -> {
      deletedItemAddedTimes.save(new DeletedItemAddedTime(old, Instant.EPOCH, expired));
      deletedItemAddedTimes.save(new DeletedItemAddedTime(pending, Instant.EPOCH, expired));
      deletedItemAddedTimes.save(new DeletedItemAddedTime(recent, Instant.EPOCH, boundary));
      new AddedTimes(deletedItemAddedTimes, clock).purgeExpiredDeletedItemAddedTimes();

      assertThat(deletedItemAddedTimes.consume(old)).isEmpty();
      assertThat(deletedItemAddedTimes.consume(recent))
          .contains(new DeletedItemAddedTime(recent, Instant.EPOCH, boundary));
      assertThat(deletedItemAddedTimes.consume(pending))
          .contains(new DeletedItemAddedTime(pending, Instant.EPOCH, expired));
      status.setRollbackOnly();
    });

    assertThat(deletedItemAddedTimes.consume(recent)).isEmpty();
  }

  @Test
  @DisplayName("Should preserve the earliest date when movie versions race")
  void shouldPreserveTheEarliestDateWhenMovieVersionsRace() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var earliest = Instant.parse("2014-05-01T12:00:00Z");
    var title =
        Movie.builder()
            .library(library)
            .title("Light")
            .externalIds(
                Set.of(
                    ExternalIdentifier.builder()
                        .externalSourceType(ExternalSourceType.TMDB)
                        .externalId("717")
                        .build()))
            .build();
    var movie = movieService.saveMovieWithMediaFile(title, file(library, earliest.plusSeconds(60)));
    var older = file(library, earliest);
    var later = file(library, earliest.plusSeconds(30));

    try (var writer =
        transactions.execute(status -> {
          movieService.addMediaFileToMovieByTmdbId("717", older).orElseThrow();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(() -> {
                    movieService.addMediaFileToMovieByTmdbId("717", later).orElseThrow();
                  }));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      writer.await(Duration.ofSeconds(10));
    }

    assertThat(movieService.findById(movie.getId()).orElseThrow().getAddedAt()).isEqualTo(earliest);
    assertThat(movieService.findMediaFiles(movie.getId())).hasSize(3);
  }

  @Test
  @DisplayName("Should keep the new episode date when metadata was fetched before attachment")
  void shouldKeepTheNewEpisodeDateWhenMetadataWasFetchedBeforeAttachment() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var show = series.saveAndFlush(Series.builder().library(library).title("Night").build());
    var season =
        seasons.saveAndFlush(
            Season.builder().series(show).library(library).seasonNumber(1).build());
    var episode =
        episodes.saveAndFlush(
            Episode.builder().episodeNumber(1).library(library).season(season).build());
    var stale = seriesService.findById(show.getId()).orElseThrow();
    var date = Instant.parse("2018-01-01T00:00:00Z");
    arrivals.attach(episode.getId(), file(library, date), null);

    try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      seriesService.refreshSeriesMetadata(
          stale,
          MetadataFixture.<Series>metadataResultBuilder()
              .entity(Series.builder().title("Midnight").titleSort("Midnight").build())
              .build(),
          run);
    }

    var updated = seriesService.findById(show.getId()).orElseThrow();
    assertThat(updated.getTitle()).isEqualTo("Midnight");
    assertThat(updated.getAddedAt()).isEqualTo(date);
  }

  @Test
  @DisplayName("Should keep the earlier version date when a refresh started before it arrived")
  void shouldKeepTheEarlierVersionDateWhenARefreshStartedBeforeItArrived() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var original = Instant.parse("2016-05-01T12:00:00Z");
    var earlier = original.minusSeconds(60);
    var title =
        Movie.builder()
            .library(library)
            .title("Morning")
            .externalIds(
                Set.of(
                    ExternalIdentifier.builder()
                        .externalSourceType(ExternalSourceType.TMDB)
                        .externalId("87")
                        .build()))
            .build();
    var stale = movieService.saveMovieWithMediaFile(title, file(library, original));
    movieService.addMediaFileToMovieByTmdbId("87", file(library, earlier)).orElseThrow();

    try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      movieService.refreshMovieMetadata(
          stale,
          MetadataFixture.<Movie>metadataResultBuilder()
              .entity(Movie.builder().title("Dawn").titleSort("Dawn").build())
              .build(),
          run);
    }

    var current = movieService.findById(stale.getId()).orElseThrow();
    assertThat(current.getTitle()).isEqualTo("Dawn");
    assertThat(current.getAddedAt()).isEqualTo(earlier);
    assertThat(movieService.findMediaFiles(current.getId())).hasSize(2);
  }

  @Test
  @DisplayName("Should date a migrated episode by the clock when it regains a file")
  void shouldDateAMigratedEpisodeByTheClockWhenItRegainsAFile() throws IOException {
    var library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.buildFakeSeriesLibrary().toBuilder()
                .firstScanPeriod(FirstScanPeriod.CLOSED)
                .build());
    var show = series.saveAndFlush(Series.builder().library(library).title("North").build());
    var season =
        seasons.saveAndFlush(
            Season.builder().series(show).library(library).seasonNumber(1).build());
    var old = Instant.parse("2011-12-12T00:00:00Z");
    var episode =
        episodes.saveAndFlush(
            Episode.builder().library(library).season(season).episodeNumber(1).build());
    upgradeFilelessItem(episode.getId());
    var clock = new MutableClock();
    var service =
        EpisodeArrivals.builder()
            .episodes(episodes)
            .files(files)
            .events(new CapturingEventPublisher())
            .addedTimes(new AddedTimes(deletedItemAddedTimes, clock))
            .clock(clock)
            .build();
    var version = file(library, old);
    transactions.executeWithoutResult(_ -> service.attach(episode.getId(), version, null));

    var restored = episodes.findById(episode.getId()).orElseThrow();
    assertThat(restored.getAddedAt()).isEqualTo(clock.instant());
    assertThat(restored.getLeftAt()).isNull();
    assertThat(series.findById(show.getId()).orElseThrow().getAddedAt()).isEqualTo(clock.instant());
  }

  @Test
  @DisplayName("Should keep the title when a version arrives during missing file cleanup")
  void shouldKeepTheTitleWhenAVersionArrivesDuringMissingFileCleanup() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var original = Instant.parse("2014-05-01T12:00:00Z");
    var title =
        Movie.builder()
            .library(library)
            .title("Nightfall")
            .externalIds(
                Set.of(
                    ExternalIdentifier.builder()
                        .externalSourceType(ExternalSourceType.TMDB)
                        .externalId("81")
                        .build()))
            .build();
    var missing = file(library, original);
    var movie = movieService.saveMovieWithMediaFile(title, missing);
    var upgrade = file(library, original.plusSeconds(60));

    try (var sweep =
        transactions.execute(status -> {
          movieService.addMediaFileToMovieByTmdbId("81", upgrade).orElseThrow();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(() ->
                      transactions.executeWithoutResult(_ ->
                          cleanup.removeMissingMediaFiles(library, List.of(missing.getId())))));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      sweep.await(Duration.ofSeconds(10));
    }

    assertThat(movieService.findById(movie.getId()).orElseThrow().getAddedAt()).isEqualTo(original);
    assertThat(movieService.findMediaFiles(movie.getId()))
        .extracting(MediaFile::getId)
        .containsExactly(upgrade.getId());
  }

  @Test
  @DisplayName(
      "Should keep the added time when a placeholder repair overlaps its episode's arrival")
  void shouldKeepTheAddedTimeWhenAPlaceholderRepairOverlapsItsEpisodesArrival() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = legacyPlaceholder(library);
    var show = episode.getSeason().getSeries();
    var time = Instant.parse("2016-02-01T00:00:00Z");
    var version = file(library, time, "Zenith - S02E03 - The Long Night.mkv");

    try (var repair =
        transactions.execute(status -> {
          arrivals.attach(episode.getId(), version, null);
          episodes.flush();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(
                      () -> seriesService.repairLegacyPlaceholders(show, 2)));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      repair.await(Duration.ofSeconds(10));
    }

    assertThat(episodes.findById(episode.getId()).orElseThrow())
        .extracting(Episode::getAddedAt, Episode::getTitle, Episode::getListing)
        .containsExactly(time, "The Long Night", EpisodeListing.NOT_LISTED);
    assertThat(files.findById(version.getId()).orElseThrow().getStatus())
        .isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
  }

  @Test
  @DisplayName("Should mark the file unlisted when it arrives during a placeholder repair")
  void shouldMarkTheFileUnlistedWhenItArrivesDuringAPlaceholderRepair() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = legacyPlaceholder(library);
    var show = episode.getSeason().getSeries();
    var time = Instant.parse("2016-02-01T00:00:00Z");
    var version = file(library, time);

    try (var arrival =
        transactions.execute(status -> {
          seriesService.repairLegacyPlaceholders(show, 2);
          episodes.flush();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(
                      () -> arrivals.attach(episode.getId(), version, "The Long Night")));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      arrival.await(Duration.ofSeconds(10));
    }

    assertThat(episodes.findById(episode.getId()).orElseThrow())
        .extracting(Episode::getAddedAt, Episode::getTitle)
        .containsExactly(time, "The Long Night");
    assertThat(files.findById(version.getId()).orElseThrow().getStatus())
        .isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
  }

  private Episode legacyPlaceholder(Library library) {
    var show = series.saveAndFlush(Series.builder().library(library).title("Zenith").build());
    var season =
        seasons.saveAndFlush(
            Season.builder().series(show).library(library).seasonNumber(2).build());
    return episodes.saveAndFlush(
        Episode.builder()
            .episodeNumber(3)
            .title("Episode 3")
            .library(library)
            .season(season)
            .build());
  }

  @Test
  @DisplayName("Should preserve season and episode dates when refresh overlaps attachment")
  void shouldPreserveSeasonAndEpisodeDatesWhenRefreshOverlapsAttachment() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var show = series.saveAndFlush(Series.builder().library(library).title("Zenith").build());
    var season =
        seasons.saveAndFlush(
            Season.builder().series(show).library(library).seasonNumber(2).build());
    var episode =
        episodes.saveAndFlush(
            Episode.builder().episodeNumber(3).library(library).season(season).build());
    var time = Instant.parse("2016-02-01T00:00:00Z");
    var version = file(library, time);
    var details =
        SeasonDetails.builder()
            .seasonNumber(2)
            .name("Winter")
            .imageSources(List.of())
            .episodes(
                List.of(
                    SeasonDetails.EpisodeDetails.builder()
                        .episodeNumber(3)
                        .name("Ice")
                        .imageSources(List.of())
                        .build()))
            .build();

    try (var refresh =
        transactions.execute(status -> {
          arrivals.attach(episode.getId(), version, null);
          episodes.flush();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(() -> {
                    try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
                      seriesService.refreshSeasonWithEpisodes(
                          SeasonWithEpisodesRequest.builder()
                              .library(library)
                              .series(show)
                              .details(details)
                              .artworkRun(run)
                              .build());
                    }
                  }));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      refresh.await(Duration.ofSeconds(10));
    }

    assertThat(episodes.findById(episode.getId()).orElseThrow().getTitle()).isEqualTo("Ice");
    assertThat(seasons.findById(season.getId()).orElseThrow().getAddedAt()).isEqualTo(time);
    assertThat(episodes.findById(episode.getId()).orElseThrow().getAddedAt()).isEqualTo(time);
  }

  @Test
  @DisplayName("Should restore the committed date when series deletion overlaps attachment")
  void shouldRestoreTheCommittedDateWhenSeriesDeletionOverlapsAttachment() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var original = matchedEpisode(library);
    var showId = original.getSeason().getSeries().getId();
    var first = Instant.parse("2016-02-01T00:00:00Z");
    var version = file(library, first);

    try (var deletion =
        transactions.execute(_ -> {
          arrivals.attach(original.getId(), version, null);
          episodes.flush();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(
                  () -> SystemWork.runAsSystemActor(() -> seriesService.deleteSeriesById(showId)));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      deletion.await(Duration.ofSeconds(10));
    }

    assertThat(series.findById(showId)).isEmpty();
    var returned = matchedEpisode(library);
    arrivals.attach(returned.getId(), file(library, first.plusSeconds(600)), null);
    assertThat(episodes.findById(returned.getId()).orElseThrow().getAddedAt()).isEqualTo(first);
  }

  private Episode matchedEpisode(Library library) {
    var show =
        series.saveAndFlush(
            Series.builder()
                .library(library)
                .title("Zenith")
                .externalIds(
                    Set.of(
                        ExternalIdentifier.builder()
                            .externalSourceType(ExternalSourceType.TMDB)
                            .externalId("914")
                            .build()))
                .build());
    var season =
        seasons.saveAndFlush(
            Season.builder().series(show).library(library).seasonNumber(2).build());
    return episodes.saveAndFlush(
        Episode.builder().episodeNumber(3).library(library).season(season).build());
  }

  @Test
  @DisplayName("Should restore the earliest date when movie deletion overlaps an upgrade")
  void shouldRestoreTheEarliestDateWhenMovieDeletionOverlapsAnUpgrade() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var first = Instant.parse("2016-02-01T00:00:00Z");
    var original =
        movieService.saveMovieWithMediaFile(
            matchedMovie(library), file(library, first.plusSeconds(60)));
    var version = file(library, first);

    try (var deletion =
        transactions.execute(_ -> {
          movieService.addMediaFileToMovieByTmdbId("914", version).orElseThrow();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(() ->
                  SystemWork.runAsSystemActor(() -> {
                    movieService.tryDeleteMovieById(original.getId());
                  }));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      deletion.await(Duration.ofSeconds(10));
    }

    assertThat(movieService.findById(original.getId())).isEmpty();
    var returned =
        movieService.saveMovieWithMediaFile(
            matchedMovie(library), file(library, first.plusSeconds(600)));
    assertThat(returned.getAddedAt()).isEqualTo(first);
  }

  private Movie matchedMovie(Library library) {
    return Movie.builder()
        .library(library)
        .title("Zenith")
        .externalIds(
            Set.of(
                ExternalIdentifier.builder()
                    .externalSourceType(ExternalSourceType.TMDB)
                    .externalId("914")
                    .build()))
        .build();
  }

  @Test
  @DisplayName("Should keep the audit date when refreshing a migrated fileless episode")
  void shouldKeepTheAuditDateWhenRefreshingAMigratedFilelessEpisode() throws IOException {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var original = matchedEpisode(library);
    var show = original.getSeason().getSeries();
    upgradeFilelessItem(original.getId());
    var details =
        SeasonDetails.builder()
            .seasonNumber(2)
            .name("Winter")
            .imageSources(List.of())
            .episodes(
                List.of(
                    SeasonDetails.EpisodeDetails.builder()
                        .episodeNumber(3)
                        .name("Ice")
                        .imageSources(List.of())
                        .build()))
            .build();

    try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      seriesService.refreshSeasonWithEpisodes(
          SeasonWithEpisodesRequest.builder()
              .series(show)
              .library(library)
              .details(details)
              .artworkRun(run)
              .build());
    }

    var updated = episodes.findById(original.getId()).orElseThrow();
    assertThat(updated.getTitle()).isEqualTo("Ice");
    assertThat(updated.getAddedAt()).isEqualTo(updated.getCreatedOn());
    assertThat(series.findById(show.getId()).orElseThrow().getAddedAt()).isNull();
  }

  // Run V144 over the stored pre-upgrade row and keep the result in PostgreSQL until JPA reads it.
  private void upgradeFilelessItem(UUID item) throws IOException {
    var upgrade =
        new ClassPathResource("db/migration/V144__Date_Items_By_File_Arrival.sql")
            .getContentAsString(StandardCharsets.UTF_8);
    transactions.executeWithoutResult(_ -> {
      jdbc.execute(
          """
          CREATE SCHEMA arrival_upgrade;
          SET LOCAL search_path TO arrival_upgrade, public;
          CREATE TABLE library (id UUID PRIMARY KEY);
          CREATE VIEW movie AS SELECT id FROM public.movie;
          CREATE VIEW episode AS SELECT id, season_id FROM public.episode;
          CREATE VIEW season AS SELECT id, series_id FROM public.season;
          CREATE VIEW media_file AS SELECT media_id FROM public.media_file;
          """);
      jdbc.update(
          """
          CREATE TABLE base_collectable AS
          SELECT id, library_id, title_sort, created_by, created_on, last_modified_by, last_modified_on
          FROM public.base_collectable WHERE id = ?
          """,
          item);
      jdbc.execute(
          """
          CREATE INDEX idx_base_collectable_library_created_id ON base_collectable (library_id, created_on, id);
          CREATE TRIGGER fill_audit_columns BEFORE UPDATE ON base_collectable
          FOR EACH ROW EXECUTE FUNCTION public.fill_audit_columns();
          SELECT set_config('streamarr.actor_id', '', true);
          """);
      jdbc.execute(upgrade);
      jdbc.execute(
          """
          SET LOCAL search_path TO public;
          UPDATE public.base_collectable item SET added_at = upgraded.added_at, left_at = upgraded.left_at
          FROM arrival_upgrade.base_collectable upgraded WHERE item.id = upgraded.id;
          DROP SCHEMA arrival_upgrade CASCADE;
          """);
    });
  }

  @Test
  @DisplayName("Should use the clock when a migrated fileless movie returns after refresh")
  void shouldUseTheClockWhenAMigratedFilelessMovieReturnsAfterRefresh() throws IOException {
    var library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder()
                .firstScanPeriod(FirstScanPeriod.CLOSED)
                .build());
    var movie = movies.saveAndFlush(matchedMovie(library));
    upgradeFilelessItem(movie.getId());

    try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      movieService.refreshMovieMetadata(
          movie,
          MetadataFixture.<Movie>metadataResultBuilder()
              .entity(Movie.builder().title("Horizon").titleSort("Horizon").build())
              .build(),
          run);
    }

    var refreshed = movieService.findById(movie.getId()).orElseThrow();
    assertThat(refreshed.getTitle()).isEqualTo("Horizon");
    assertThat(refreshed.getAddedAt()).isEqualTo(refreshed.getCreatedOn());
    var discovered = refreshed.getCreatedOn().plusSeconds(60);
    var replacement = file(library, null);
    replacement.setDiscoveredAt(discovered);

    var returned = movieService.addMediaFileToMovieByTmdbId("914", replacement).orElseThrow();
    assertThat(returned.getAddedAt()).isEqualTo(discovered);
    assertThat(returned.getLeftAt()).isNull();
  }

  @Test
  @DisplayName("Should leave an unknown departure expired when deleting a migrated movie")
  void shouldLeaveAnUnknownDepartureExpiredWhenDeletingAMigratedMovie() throws IOException {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie = movies.saveAndFlush(matchedMovie(library));
    upgradeFilelessItem(movie.getId());
    var original = movieService.findById(movie.getId()).orElseThrow().getAddedAt();

    assertThat(movieService.tryDeleteMovieById(movie.getId())).isTrue();

    var replacement = file(library, original.minusSeconds(10));
    var discovered = original.plusSeconds(60);
    replacement.setDiscoveredAt(discovered);
    var returned = movieService.saveMovieWithMediaFile(matchedMovie(library), replacement);
    assertThat(returned.getAddedAt()).isEqualTo(discovered);
  }

  @Test
  @DisplayName("Should leave an unknown departure expired when deleting a migrated series")
  void shouldLeaveAnUnknownDepartureExpiredWhenDeletingAMigratedSeries() throws IOException {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = matchedEpisode(library);
    upgradeFilelessItem(episode.getId());
    var original = episodes.findById(episode.getId()).orElseThrow().getAddedAt();

    seriesService.deleteSeriesById(episode.getSeason().getSeries().getId());

    var returned = matchedEpisode(library);
    var replacement = file(library, original.minusSeconds(10));
    var discovered = original.plusSeconds(60);
    replacement.setDiscoveredAt(discovered);
    arrivals.attach(returned.getId(), replacement, null);
    assertThat(episodes.findById(returned.getId()).orElseThrow().getAddedAt())
        .isEqualTo(discovered);
  }

  @Test
  @DisplayName("Should reject episode cleanup when there is no transaction")
  void shouldRejectEpisodeCleanupWhenThereIsNoTransaction() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = matchedEpisode(library);
    var added = Instant.parse("2016-02-01T00:00:00Z");
    var missing = file(library, added);
    arrivals.attach(episode.getId(), missing, null);
    var ids = List.of(missing.getId());

    assertThatThrownBy(() -> cleanup.removeMissingMediaFiles(library, ids))
        .isInstanceOf(IllegalTransactionStateException.class);

    assertThat(files.findById(missing.getId())).isPresent();
    assertThat(series.findById(episode.getSeason().getSeries().getId()).orElseThrow().getAddedAt())
        .isEqualTo(added);
  }

  @ParameterizedTest
  @CsvSource({
    "PT24H, 2015-01-01T00:00:00Z, 2020-01-01T00:00:00Z, 2021-02-01T00:00:00Z",
    "PT24H, 2020-01-01T00:00:00Z, 2015-01-01T00:00:00Z, 2021-02-01T00:00:00Z",
    "PT24H0.000001S, 2015-01-01T00:00:00Z, 2020-01-01T00:00:00Z, 2026-01-02T00:00:00.000001Z",
    "PT24H0.000001S, 2020-01-01T00:00:00Z, 2015-01-01T00:00:00Z, 2026-01-02T00:00:00.000001Z"
  })
  @DisplayName(
      "Should preserve the return date when movie versions arrive in separate transactions")
  void shouldPreserveTheReturnDateWhenMovieVersionsArriveInSeparateTransactions(
      Duration absence, Instant first, Instant second, Instant expected) {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var left = Instant.parse("2026-01-01T00:00:00Z");
    var deleted =
        new DeletedItemAddedTime(
            new DeletedItemAddedTime.Key(library.getId(), "914"),
            Instant.parse("2021-02-01T00:00:00Z"),
            left);
    transactions.executeWithoutResult(_ -> deletedItemAddedTimes.save(deleted));
    var replacement = file(library, first);
    replacement.setDiscoveredAt(left.plus(absence));
    var returned = movieService.saveMovieWithMediaFile(matchedMovie(library), replacement);

    movieService.addMediaFileToMovieByTmdbId("914", file(library, second)).orElseThrow();

    assertThat(movieService.findById(returned.getId()).orElseThrow().getAddedAt())
        .isEqualTo(expected);
  }

  @Test
  @DisplayName(
      "Should preserve the restored parent dates when another transaction adds an episode version")
  void shouldPreserveTheRestoredParentDatesWhenAnotherTransactionAddsAnEpisodeVersion() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = matchedEpisode(library);
    var season = episode.getSeason();
    var original = Instant.parse("2016-02-01T00:00:00Z");
    var first = file(library, original);
    arrivals.attach(episode.getId(), first, null);
    transactions.executeWithoutResult(
        _ -> cleanup.removeMissingMediaFiles(library, List.of(first.getId())));
    assertThat(series.findById(season.getSeries().getId()).orElseThrow().getAddedAt()).isNull();

    var departed = episodes.findById(episode.getId()).orElseThrow();
    assertThat(departed.getLeftAt()).isNotNull();
    var returned = file(library, original.minusSeconds(10));
    returned.setDiscoveredAt(departed.getLeftAt().plus(Duration.ofDays(1)));
    arrivals.attach(episode.getId(), returned, null);
    arrivals.attach(episode.getId(), file(library, original.minusSeconds(20)), null);

    assertThat(episodes.findById(episode.getId()).orElseThrow().getAddedAt()).isEqualTo(original);
    assertThat(seasons.findById(season.getId()).orElseThrow().getAddedAt()).isEqualTo(original);
    assertThat(series.findById(season.getSeries().getId()).orElseThrow().getAddedAt())
        .isEqualTo(original);
  }

  @Test
  @DisplayName(
      "Should keep the arriving episode's date when cleanup removes the newest episode's file concurrently")
  void shouldKeepTheArrivingEpisodesDateWhenCleanupRemovesTheNewestEpisodesFileConcurrently()
      throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var leaving = matchedEpisode(library);
    var season = leaving.getSeason();
    var arriving =
        episodes.saveAndFlush(
            Episode.builder().season(season).library(library).episodeNumber(4).build());
    var date = Instant.parse("2020-06-01T12:00:00Z");
    var missing = file(library, date.plusSeconds(60));
    arrivals.attach(leaving.getId(), missing, null);
    var version = file(library, date);

    overlapArrival(
        () -> arrivals.attach(arriving.getId(), version, null),
        () ->
            transactions.executeWithoutResult(
                _ -> cleanup.removeMissingMediaFiles(library, List.of(missing.getId()))));

    assertThat(seriesService.findSeasonById(season.getId()).orElseThrow().getAddedAt())
        .isEqualTo(date);
    assertThat(seriesService.findById(season.getSeries().getId()).orElseThrow().getAddedAt())
        .isEqualTo(date);
  }

  @Test
  @DisplayName("Should keep an episode's file when it arrives while cleanup removes it as missing")
  void shouldKeepAnEpisodesFileWhenItArrivesWhileCleanupRemovesItAsMissing() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = matchedEpisode(library);
    var date = Instant.parse("2020-06-01T12:00:00Z");
    var returned = file(library, date);

    overlapArrival(
        () -> arrivals.attach(episode.getId(), returned, null),
        () -> removeMissing(library, returned));

    assertThat(files.findById(returned.getId()).orElseThrow().getMediaId())
        .isEqualTo(episode.getId());
    assertThat(episodes.findById(episode.getId()).orElseThrow().getAddedAt()).isEqualTo(date);
  }

  @Test
  @DisplayName("Should keep a movie's file when it arrives while cleanup removes it as missing")
  void shouldKeepAMoviesFileWhenItArrivesWhileCleanupRemovesItAsMissing() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var date = Instant.parse("2020-06-01T12:00:00Z");
    var returned = file(library, date);

    overlapArrival(
        () -> movieService.saveMovieWithMediaFile(matchedMovie(library), returned),
        () -> removeMissing(library, returned));

    var movie = movies.findInLibraryByTmdbId(library.getId(), "914").orElseThrow();
    assertThat(movieService.findMediaFiles(movie.getId()))
        .extracting(MediaFile::getId)
        .containsExactly(returned.getId());
  }

  @Test
  @DisplayName("Should keep the time an episode left when two cleanups remove its file")
  void shouldKeepTheTimeAnEpisodeLeftWhenTwoCleanupsRemoveItsFile() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episodeId = matchedEpisode(library).getId();
    var missing = file(library, Instant.parse("2020-06-01T12:00:00Z"));
    arrivals.attach(episodeId, missing, null);
    var left = new AtomicReference<Instant>();

    overlapArrival(
        () -> {
          removeMissing(library, missing);
          left.set(episodes.findById(episodeId).orElseThrow().getLeftAt());
        },
        () -> removeMissing(library, missing));

    assertThat(episodes.findById(episodeId).orElseThrow().getLeftAt())
        .isCloseTo(left.get(), within(1, ChronoUnit.MILLIS));
  }

  private void removeMissing(Library library, MediaFile file) {
    transactions.executeWithoutResult(
        _ -> cleanup.removeMissingMediaFiles(library, List.of(file.getId())));
  }

  @Test
  @DisplayName("Should refuse an episode's file when cleanup already removed it")
  void shouldRefuseAnEpisodesFileWhenCleanupAlreadyRemovedIt() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = matchedEpisode(library);
    var removed = file(library, Instant.parse("2020-06-01T12:00:00Z"));
    removeMissing(library, removed);
    var episodeId = episode.getId();

    assertThatThrownBy(() -> arrivals.attach(episodeId, removed, null))
        .isInstanceOf(OptimisticLockingFailureException.class);

    assertThat(files.findByLibraryId(library.getId())).isEmpty();
    assertThat(episodes.findById(episodeId).orElseThrow().getAddedAt()).isNull();
  }

  private void overlapArrival(Runnable arrival, Runnable concurrentWork) throws Exception {
    try (var task =
        transactions.execute(_ -> {
          arrival.run();
          episodes.flush();
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other = BoundedTask.start(() -> SystemWork.runAsSystemActor(concurrentWork));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      task.await(Duration.ofSeconds(10));
    }
  }

  @Test
  @DisplayName("Should keep the earlier version date when a movie refresh overlaps its arrival")
  void shouldKeepTheEarlierVersionDateWhenAMovieRefreshOverlapsItsArrival() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var earlier = Instant.parse("2016-02-01T00:00:00Z");
    var movie =
        movieService.saveMovieWithMediaFile(
            matchedMovie(library), file(library, earlier.plusSeconds(60)));
    var version = file(library, earlier);
    var metadata =
        MetadataFixture.<Movie>metadataResultBuilder()
            .entity(Movie.builder().title("Dawn").titleSort("Dawn").build())
            .build();

    overlapArrival(
        () -> movieService.addMediaFileToMovieByTmdbId("914", version).orElseThrow(),
        () -> {
          try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
            movieService.refreshMovieMetadata(movie, metadata, run);
          }
        });

    var updated = movieService.findById(movie.getId()).orElseThrow();
    assertThat(updated.getTitle()).isEqualTo("Dawn");
    assertThat(updated.getAddedAt()).isEqualTo(earlier);
  }

  @Test
  @DisplayName("Should keep the newest episode date when a series refresh overlaps its arrival")
  void shouldKeepTheNewestEpisodeDateWhenASeriesRefreshOverlapsItsArrival() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var episode = matchedEpisode(library);
    var show = episode.getSeason().getSeries();
    var newest = Instant.parse("2016-02-01T00:00:00Z");
    var version = file(library, newest);
    var metadata =
        MetadataFixture.<Series>metadataResultBuilder()
            .entity(Series.builder().title("Midnight").titleSort("Midnight").build())
            .build();

    overlapArrival(
        () -> arrivals.attach(episode.getId(), version, null),
        () -> {
          try (var run = artwork.openRun("refresh", ImageRefreshMode.PRESERVE)) {
            seriesService.refreshSeriesMetadata(show, metadata, run);
          }
        });

    var updated = seriesService.findById(show.getId()).orElseThrow();
    assertThat(updated.getTitle()).isEqualTo("Midnight");
    assertThat(updated.getAddedAt()).isEqualTo(newest);
  }

  @Test
  @DisplayName("Should restore the original movie date when an earlier return rolled back")
  void shouldRestoreTheOriginalMovieDateWhenAnEarlierReturnRolledBack() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var original = Instant.parse("2016-02-01T00:00:00Z");
    removeMatchedMovie(library, original);
    var replacement = file(library, original.plusSeconds(60));

    var attempted =
        transactions.execute(status -> {
          var movie = movieService.saveMovieWithMediaFile(matchedMovie(library), replacement);
          status.setRollbackOnly();
          return movie;
        });
    assertThat(attempted.getAddedAt()).isEqualTo(original);
    assertThat(movieService.findById(attempted.getId())).isEmpty();

    var returned =
        movieService.saveMovieWithMediaFile(
            matchedMovie(library), file(library, original.plusSeconds(120)));

    assertThat(returned.getAddedAt()).isEqualTo(original);
    assertNoSavedAddedTimes(library);
  }

  @Test
  @DisplayName("Should restore the latest deleted movie's date when its title was deleted twice")
  void shouldRestoreTheLatestDeletedMoviesDateWhenItsTitleWasDeletedTwice() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var key = new DeletedItemAddedTime.Key(library.getId(), "914");
    var added = Instant.parse("2021-02-01T00:00:00Z");
    var left = Instant.parse("2026-01-01T00:00:00Z");
    transactions.executeWithoutResult(_ -> {
      deletedItemAddedTimes.save(
          new DeletedItemAddedTime(key, added.minusSeconds(60), left.minus(Duration.ofHours(1))));
      deletedItemAddedTimes.save(new DeletedItemAddedTime(key, added, left));
    });
    var replacement = file(library, added.minusSeconds(120));
    replacement.setDiscoveredAt(left.plus(Duration.ofDays(1)));

    var returned = movieService.saveMovieWithMediaFile(matchedMovie(library), replacement);

    assertThat(returned.getAddedAt()).isEqualTo(added);
    assertNoSavedAddedTimes(library);
  }

  @Test
  @DisplayName("Should give a deleted movie's date to one return when two returns overlap")
  void shouldGiveADeletedMoviesDateToOneReturnWhenTwoReturnsOverlap() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var key = new DeletedItemAddedTime.Key(library.getId(), "914");
    var added = Instant.parse("2021-02-01T00:00:00Z");
    var deleted = new DeletedItemAddedTime(key, added, added.plusSeconds(60));
    transactions.executeWithoutResult(_ -> deletedItemAddedTimes.save(deleted));

    try (var second =
        transactions.execute(_ -> {
          assertThat(deletedItemAddedTimes.consume(key)).contains(deleted);
          var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
          var other =
              BoundedTask.start(
                  () -> transactions.execute(_ -> deletedItemAddedTimes.consume(key)));
          PostgresLockTestSupport.awaitWaitersBehind(jdbc, pid, 1);
          return other;
        })) {
      assertThat(second.await(Duration.ofSeconds(10))).isEmpty();
    }
  }

  private void assertNoSavedAddedTimes(Library library) {
    assertThat(
            jdbc.queryForList(
                "SELECT provider_id FROM deleted_item_added_time WHERE library_id = ?",
                String.class,
                library.getId()))
        .isEmpty();
  }

  private void removeMatchedMovie(Library library, Instant added) {
    var movie = movieService.saveMovieWithMediaFile(matchedMovie(library), file(library, added));
    assertThat(movieService.tryDeleteMovieById(movie.getId())).isTrue();
  }

  @Test
  @DisplayName("Should clear only that library's saved added times when a library is removed")
  void shouldClearOnlyThatLibrarysSavedAddedTimesWhenALibraryIsRemoved() {
    var removed = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var kept = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var original = Instant.parse("2016-02-01T00:00:00Z");
    removeMatchedMovie(removed, original.minusSeconds(60));
    removeMatchedMovie(kept, original);

    var admin = auth.createAdminIdentity();
    try {
      var removal = management.removeLibrary(auth.identityOf(admin), removed.getId());
      assertThat(removal).isEqualTo(new Outcome.Accepted<>(removed.getId()));
    } finally {
      auth.deleteIdentity(admin);
    }

    assertThat(libraries.findById(removed.getId())).isEmpty();
    assertNoSavedAddedTimes(removed);
    var returned =
        movieService.saveMovieWithMediaFile(
            matchedMovie(kept), file(kept, original.plusSeconds(120)));
    assertThat(returned.getAddedAt()).isEqualTo(original);
  }
}
