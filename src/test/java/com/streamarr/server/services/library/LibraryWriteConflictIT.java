package com.streamarr.server.services.library;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.streamarr.server.support.HeldResponses.held;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.streamarr.server.domain.ExternalAgentStrategy;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryBackend;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.auth.SystemActor;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.ImageFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.ImageRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.LibraryOperationDriver;
import com.streamarr.server.support.PostgresLockTestSupport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@Isolated
@Tag("IntegrationTest")
@DisplayName("Library Write Conflict Integration Tests")
class LibraryWriteConflictIT extends AbstractScanningIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(20);

  private static final TmdbMovie INCEPTION = new TmdbMovie("27205", "Inception", "2010-07-16");
  private static final TmdbMovie INTERSTELLAR =
      new TmdbMovie("157336", "Interstellar", "2014-11-05");

  @Autowired private LibraryManagementService libraryManagementService;
  @Autowired private LibraryOperationDriver libraryOperationDriver;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;
  @Autowired private ImageRepository imageRepository;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DataSource dataSource;

  @TempDir Path tempDir;

  @BeforeEach
  void cleanupDatabase() {
    wireMock.resetAll();
    jdbcTemplate.update("DELETE FROM primary_artwork_scheduled_tasks");
    mediaFileRepository.deleteAll();
    episodeRepository.deleteAll();
    seasonRepository.deleteAll();
    seriesRepository.deleteAll();
    movieRepository.deleteAll();
    libraryRepository.deleteAll();
  }

  @Test
  @DisplayName(
      "Should store one media file without failing either writer when two writers store the same"
          + " path at once")
  void shouldStoreOneMediaFileWithoutFailingEitherWriterWhenTwoWritersStoreTheSamePathAtOnce()
      throws Exception {
    var library = createLibrary(MediaType.MOVIE);
    var file = createFile("Inception (2010)/Inception (2010).mkv");
    stubEmptyMovieSearch();

    try (var inserts = new HeldInserts("media_file")) {
      discoverAtOnce(library, List.of(file, file), inserts::releaseOnceBothWait);
    }

    assertThat(mediaFileRepository.findByLibraryId(library.getId()))
        .singleElement()
        .extracting(MediaFile::getFilepathUri)
        .isEqualTo(FilepathCodec.encode(file));
  }

  @Test
  @DisplayName(
      "Should create one movie holding both files when two writers match versions of the same"
          + " movie at once")
  void shouldCreateOneMovieHoldingBothFilesWhenTwoWritersMatchVersionsOfTheSameMovieAtOnce()
      throws Exception {
    var library = createLibrary(MediaType.MOVIE);
    var first = createFile("Inception (2010)/Inception (2010).mkv");
    var second = createFile("Inception (2010) 4K/Inception (2010).mkv");
    wireMock.stubFor(INCEPTION.search());
    wireMock.stubFor(held(INCEPTION.metadata()));

    discoverAtOnce(library, List.of(first, second), this::releaseBothHeldResponses);

    var movies = movieRepository.findByLibrary_Id(library.getId());
    assertThat(movies).hasSize(1);
    assertThat(matchedItemIds(library)).containsOnly(movies.getFirst().getId()).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should create one series when two writers match episodes of the same series at once")
  void shouldCreateOneSeriesWhenTwoWritersMatchEpisodesOfTheSameSeriesAtOnce() throws Exception {
    var library = createLibrary(MediaType.SERIES);
    var first = createFile("Breaking Bad/Season 01/breaking.bad.s01e01.mkv");
    var second = createFile("Breaking Bad/Season 02/breaking.bad.s02e01.mkv");
    stubSeriesSearch();
    wireMock.stubFor(held(seriesMetadata()));
    wireMock.stubFor(seasonDetails(1));
    wireMock.stubFor(seasonDetails(2));

    discoverAtOnce(library, List.of(first, second), this::releaseBothHeldResponses);

    var series = onlySeriesIn(library);
    assertThat(matchedItemIds(library))
        .containsExactlyInAnyOrder(episodeIdOf(series, 1, 1), episodeIdOf(series, 2, 1));
  }

  @Test
  @DisplayName(
      "Should create one season when two writers match episodes of the same season at once")
  void shouldCreateOneSeasonWhenTwoWritersMatchEpisodesOfTheSameSeasonAtOnce() throws Exception {
    var library = createLibrary(MediaType.SERIES);
    stubSeriesSearch();
    wireMock.stubFor(seriesMetadata());
    wireMock.stubFor(seasonDetails(2));
    wireMock.stubFor(held(seasonDetails(1)));
    var storedFirst = createFile("Breaking Bad/Season 02/breaking.bad.s02e01.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), storedFirst);
    var first = createFile("Breaking Bad/Season 01/breaking.bad.s01e01.mkv");
    var second = createFile("Breaking Bad/Season 01/breaking.bad.s01e02.mkv");

    discoverAtOnce(library, List.of(first, second), this::releaseBothHeldResponses);

    var series = onlySeriesIn(library);
    assertThat(seasonRepository.findBySeriesIdOrderBySeasonNumber(series.getId()))
        .extracting(Season::getSeasonNumber)
        .containsExactly(1, 2);
    assertThat(matchedItemIds(library))
        .containsExactlyInAnyOrder(
            episodeIdOf(series, 1, 1), episodeIdOf(series, 1, 2), episodeIdOf(series, 2, 1));
  }

  @Test
  @DisplayName(
      "Should create one episode when two writers match versions of an episode the provider does"
          + " not list at once")
  void shouldCreateOneEpisodeWhenTwoWritersMatchVersionsOfAnEpisodeTheProviderDoesNotListAtOnce()
      throws Exception {
    var library = createLibrary(MediaType.SERIES);
    stubSeriesSearch();
    wireMock.stubFor(seriesMetadata());
    wireMock.stubFor(seasonDetails(1));
    var storedFirst = createFile("Breaking Bad/Season 01/breaking.bad.s01e01.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), storedFirst);
    var first = createFile("Breaking Bad/Season 01/breaking.bad.s01e99.mkv");
    var second = createFile("Breaking Bad/Season 01/breaking.bad.s01e99.1080p.mkv");

    try (var inserts = new HeldInserts("base_collectable")) {
      discoverAtOnce(library, List.of(first, second), inserts::releaseOnceBothWait);
    }

    var series = onlySeriesIn(library);
    var unlisted = episodeIdOf(series, 1, 99);
    assertThat(mediaFileRepository.findByLibraryId(library.getId()))
        .extracting(MediaFile::getMediaId, MediaFile::getStatus)
        .containsExactlyInAnyOrder(
            tuple(episodeIdOf(series, 1, 1), MediaFileStatus.MATCHED),
            tuple(unlisted, MediaFileStatus.EPISODE_NOT_LISTED),
            tuple(unlisted, MediaFileStatus.EPISODE_NOT_LISTED));
  }

  @Test
  @DisplayName(
      "Should use the movie another server instance stored and finish the scan healthy when both"
          + " create the same movie")
  void shouldUseTheMovieAnotherServerInstanceStoredAndFinishTheScanHealthyWhenBothCreateIt()
      throws Exception {
    var library = createLibrary(MediaType.MOVIE);
    var inceptionFile = createFile("Inception (2010)/Inception (2010).mkv");
    createFile("Interstellar (2014)/Interstellar (2014).mkv");
    wireMock.stubFor(INCEPTION.search());
    wireMock.stubFor(held(INCEPTION.metadata()));
    wireMock.stubFor(INTERSTELLAR.search());
    wireMock.stubFor(INTERSTELLAR.metadata());
    startProbeScheduler();

    Movie storedByAnotherInstance;
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      heldResponses.awaitHeldResponses(1, BOUND);
      storedByAnotherInstance = storeMovie(library, INCEPTION);
      heldResponses.release();
      scan.await(BOUND);
    }

    assertThat(libraryRepository.findById(library.getId()).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.HEALTHY);
    assertThat(movieRepository.findByLibrary_Id(library.getId()))
        .extracting(Movie::getTitle)
        .containsExactlyInAnyOrder("Inception", "Interstellar");
    assertThat(matchedItemIds(library)).hasSize(2);
    assertThat(mediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(inceptionFile)))
        .get()
        .extracting(MediaFile::getMediaId)
        .isEqualTo(storedByAnotherInstance.getId());
  }

  @Test
  @DisplayName(
      "Should keep the match that another server instance stores when this instance updates the"
          + " stored file's name")
  void shouldKeepTheMatchAnotherServerInstanceStoresWhenThisInstanceUpdatesTheStoredFilesName()
      throws Exception {
    var library = createLibrary(MediaType.MOVIE);
    var file = createFile("Inception (2010)/Inception (2010).mkv");
    var movie = storeMovie(library, INCEPTION);
    var stored =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .status(MediaFileStatus.UNMATCHED)
                .filename("an older name.mkv")
                .filepathUri(FilepathCodec.encode(file))
                .libraryId(library.getId())
                .build());
    stubEmptyMovieSearch();

    try (var otherInstance =
            openHeldTransaction(
                "UPDATE media_file SET status = 'MATCHED', media_id = ? WHERE id = ?",
                movie.getId(),
                stored.getId());
        var walk = discover(library, file)) {
      otherInstance.commitOnceWaiting("%update%media_file%", 1);
      walk.await(BOUND);
    }

    assertThat(mediaFileRepository.findById(stored.getId()))
        .hasValueSatisfying(kept -> {
          assertThat(kept.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
          assertThat(kept.getMediaId()).isEqualTo(movie.getId());
          assertThat(kept.getFilename()).isEqualTo("Inception (2010).mkv");
        });
  }

  @Test
  @DisplayName("Should load unrelated seasons concurrently when one scan discovers both")
  void shouldLoadUnrelatedSeasonsConcurrentlyWhenOneScanDiscoversBoth() throws Exception {
    var library = createLibrary(MediaType.SERIES);
    stubSeriesSearch();
    wireMock.stubFor(seriesMetadata());
    // Season numbers 16 apart can share a map bucket even though the listings are independent.
    wireMock.stubFor(held(seasonDetails(1)));
    wireMock.stubFor(held(seasonDetails(17)));
    createFile("Breaking Bad/Season 01/Breaking.Bad.S01E01.mkv");
    createFile("Breaking Bad/Season 17/Breaking.Bad.S17E01.mkv");
    startProbeScheduler();

    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      try {
        heldResponses.awaitHeldResponses(2, BOUND);
      } finally {
        heldResponses.release();
      }

      scan.await(BOUND);
    }

    var series = onlySeriesIn(library);
    assertThat(matchedItemIds(library))
        .containsExactlyInAnyOrder(episodeIdOf(series, 1, 1), episodeIdOf(series, 17, 1));
  }

  @Test
  @DisplayName("Should match a new version when a refresh lists the episode during discovery")
  void shouldMatchANewVersionWhenARefreshListsTheEpisodeDuringDiscovery() throws Exception {
    var library = createLibrary(MediaType.SERIES);
    stubSeriesSearch();
    wireMock.stubFor(seriesMetadata());
    wireMock.stubFor(seasonDetails(1));
    var first = createFile("Breaking Bad/Season 01/breaking.bad.s01e99.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), first);
    var episodeId = episodeIdOf(onlySeriesIn(library), 1, 99);
    var version = createFile("Breaking Bad/Season 01/breaking.bad.s01e99.1080p.mkv");

    try (var refresh =
            openHeldTransaction("UPDATE episode SET listing = 'LISTED' WHERE id = ?", episodeId);
        var discovery = discover(library, version)) {
      refresh.commitOnceWaiting("%", 1);
      discovery.await(BOUND);
    }

    assertThat(mediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(version)))
        .hasValueSatisfying(file -> {
          assertThat(file.getMediaId()).isEqualTo(episodeId);
          assertThat(file.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
        });
  }

  @Test
  @DisplayName("Should match every new file when another writer adds an episode during a scan")
  void shouldMatchEveryNewFileWhenAnotherWriterAddsAnEpisodeDuringAScan() throws Exception {
    var library = createLibrary(MediaType.SERIES);
    stubSeriesSearch();
    wireMock.stubFor(seriesMetadata());
    wireMock.stubFor(seasonDetails(1));
    var pilot = createFile("Breaking Bad/Season 01/Breaking.Bad.S01E01.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), pilot);
    var series = onlySeriesIn(library);
    var season = seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), 1).orElseThrow();
    imageRepository.saveAndFlush(
        ImageFixture.imageBuilder(season.getId())
            .entityType(ImageEntityType.SEASON)
            .path("season/poster.jpg")
            .key("/poster.jpg")
            .build());
    wireMock.stubFor(
        held(
            get(urlPathEqualTo("/tv/1396/season/1"))
                .willReturn(
                    okJson(
                        """
                        {"id": 1, "name": "Season 1", "season_number": 1, "episodes": [
                          {"episode_number": 1, "name": "One"}, {"episode_number": 2, "name": "Two"},
                          {"episode_number": 3, "name": "Three"}, {"episode_number": 4, "name": "Four"}]}
                        """))));
    createFile("Breaking Bad/Season 01/Breaking.Bad.S01E03.mkv");
    createFile("Breaking Bad/Season 01/Breaking.Bad.S01E04.mkv");
    startProbeScheduler();

    var third = UUID.randomUUID();
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      heldResponses.awaitHeldResponses(1, BOUND);
      try (var writer =
          openHeldTransaction(
              """
              WITH item AS (
                INSERT INTO base_collectable (id, library_id, title)
                VALUES (?, ?, 'Episode 3') RETURNING id
              )
              INSERT INTO episode (id, season_id, episode_number) SELECT id, ?, 3 FROM item
              """,
              third,
              library.getId(),
              season.getId())) {
        heldResponses.release();
        writer.commitOnceWaiting("%", 1);
      }

      scan.await(BOUND);
    }

    assertThat(matchedItemIds(library))
        .containsExactlyInAnyOrder(episodeIdOf(series, 1, 1), third, episodeIdOf(series, 1, 4));
    assertThat(episodeRepository.findById(third).orElseThrow().getTitle()).isEqualTo("Three");
  }

  @Test
  @DisplayName("Should use the listed episode when refresh and the watcher insert the same number")
  void shouldUseTheListedEpisodeWhenRefreshAndTheWatcherInsertTheSameNumber() throws Exception {
    var library = createLibrary(MediaType.SERIES);
    stubSeriesSearch();
    wireMock.stubFor(seriesMetadata());
    wireMock.stubFor(seasonDetails(1));
    var pilot = createFile("Breaking Bad/Season 01/Breaking.Bad.S01E01.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), pilot);
    var series = onlySeriesIn(library);
    var season = seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), 1).orElseThrow();
    var third = createFile("Breaking Bad/Season 01/Breaking.Bad.S01E03.mkv");
    var listed = UUID.randomUUID();

    try (var refresh =
            openHeldTransaction("SELECT id FROM season WHERE id = ? FOR UPDATE", season.getId());
        var watcher = discover(library, third)) {
      refresh.awaitWaiters("%", 1);
      try (var insert =
          refresh
              .connection()
              .prepareStatement(
                  """
                  WITH item AS (
                    INSERT INTO base_collectable (id, library_id, title)
                    VALUES (?, ?, 'Three') RETURNING id
                  )
                  INSERT INTO episode (id, season_id, episode_number, listing)
                  SELECT id, ?, 3, 'LISTED' FROM item
                  """)) {
        insert.setObject(1, listed);
        insert.setObject(2, library.getId());
        insert.setObject(3, season.getId());
        insert.execute();
      }

      refresh.connection().commit();
      watcher.await(BOUND);
    }

    assertThat(matchedItemIds(library))
        .containsExactlyInAnyOrder(episodeIdOf(series, 1, 1), listed);
    assertThat(episodeIdOf(series, 1, 3)).isEqualTo(listed);
  }

  // --- Helpers ---

  // Each writer is a file discovery on its own thread, so neither waits for the other. Either
  // writer's failure fails the test.
  private void discoverAtOnce(Library library, List<Path> files, BoundedTask.Action whileRunning)
      throws Exception {
    try (var first = discover(library, files.getFirst());
        var second = discover(library, files.getLast())) {
      whileRunning.run();
      first.await(BOUND);
      second.await(BOUND);
    }
  }

  private BoundedTask<Void> discover(Library library, Path file) {
    return BoundedTask.start(
        () -> libraryManagementService.processDiscoveredFile(library.getId(), file));
  }

  private void releaseBothHeldResponses() throws InterruptedException {
    heldResponses.awaitHeldResponses(2, BOUND);
    heldResponses.release();
  }

  private Movie storeMovie(Library library, TmdbMovie movie) {
    return movieRepository.saveAndFlush(
        Movie.builder()
            .title(movie.title())
            .library(library)
            .externalIds(
                Set.of(
                    ExternalIdentifier.builder()
                        .externalSourceType(ExternalSourceType.TMDB)
                        .externalId(movie.tmdbId())
                        .build()))
            .build());
  }

  private List<UUID> matchedItemIds(Library library) {
    var files = mediaFileRepository.findByLibraryId(library.getId());
    assertThat(files).extracting(MediaFile::getStatus).containsOnly(MediaFileStatus.MATCHED);
    return files.stream().map(MediaFile::getMediaId).toList();
  }

  private Series onlySeriesIn(Library library) {
    var series = seriesRepository.findByLibrary_Id(library.getId());
    assertThat(series).hasSize(1);
    return series.getFirst();
  }

  private UUID episodeIdOf(Series series, int seasonNumber, int episodeNumber) {
    var season =
        seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), seasonNumber).orElseThrow();
    return episodeRepository
        .findBySeasonIdAndEpisodeNumber(season.getId(), episodeNumber)
        .orElseThrow()
        .getId();
  }

  private Library createLibrary(MediaType type) {
    return libraryRepository.saveAndFlush(
        Library.builder()
            .name("Library Write Conflicts")
            .backend(LibraryBackend.LOCAL)
            .status(LibraryStatus.HEALTHY)
            .filepathUri(FilepathCodec.encode(tempDir))
            .externalAgentStrategy(ExternalAgentStrategy.TMDB)
            .type(type)
            .build());
  }

  private Path createFile(String relativePath) throws IOException {
    var file = tempDir.resolve(relativePath);
    Files.createDirectories(file.getParent());
    return Files.createFile(file);
  }

  private void stubEmptyMovieSearch() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                okJson(
                    """
                    {"page": 1, "results": [], "total_results": 0, "total_pages": 0}
                    """)));
  }

  private void stubSeriesSearch() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo("Breaking Bad"))
            .willReturn(
                okJson(
                    """
                    {"page": 1, "total_results": 1, "total_pages": 1, "results": [{"id": 1396,
                      "name": "Breaking Bad", "original_name": "Breaking Bad",
                      "first_air_date": "2008-01-20", "popularity": 100.0}]}
                    """)));
  }

  private static MappingBuilder seriesMetadata() {
    return get(urlPathEqualTo("/tv/1396"))
        .willReturn(
            okJson(
                """
                {"id": 1396, "name": "Breaking Bad", "original_name": "Breaking Bad",
                  "first_air_date": "2008-01-20", "overview": "A teacher turns to crime.",
                  "episode_run_time": [], "genres": [], "production_companies": [],
                  "credits": {"id": 1396, "cast": [], "crew": []},
                  "content_ratings": {"results": []}, "external_ids": {}}
                """));
  }

  private static MappingBuilder seasonDetails(int seasonNumber) {
    return get(urlPathEqualTo("/tv/1396/season/" + seasonNumber))
        .willReturn(
            okJson(
                """
                {"id": %1$d, "name": "Season %1$d", "season_number": %1$d, "episodes": [
                  {"id": %1$d01, "episode_number": 1, "season_number": %1$d, "name": "One"},
                  {"id": %1$d02, "episode_number": 2, "season_number": %1$d, "name": "Two"}]}
                """
                    .formatted(seasonNumber)));
  }

  private record TmdbMovie(String tmdbId, String title, String releaseDate) {

    MappingBuilder search() {
      return get(urlPathEqualTo("/search/movie"))
          .withQueryParam("query", equalTo(title))
          .willReturn(
              okJson(
                  """
                  {"page": 1, "total_results": 1, "total_pages": 1, "results": [{"id": %s,
                    "title": "%s", "original_title": "%s", "release_date": "%s",
                    "popularity": 100.0}]}
                  """
                      .formatted(tmdbId, title, title, releaseDate)));
    }

    MappingBuilder metadata() {
      return get(urlPathEqualTo("/movie/" + tmdbId))
          .willReturn(
              okJson(
                  """
                  {"id": %s, "title": "%s", "original_title": "%s", "release_date": "%s",
                    "overview": "", "runtime": 148, "genres": [], "production_companies": [],
                    "credits": {"id": %s, "cast": [], "crew": []}, "release_dates": {"results": []}}
                  """
                      .formatted(tmdbId, title, title, releaseDate, tmdbId)));
    }
  }

  // Holds back every insert into the table until released, so that both writers reach their
  // insert before either one stores its row.
  private final class HeldInserts implements AutoCloseable {

    private final String table;
    private final HeldTransaction transaction;

    private HeldInserts(String table) throws SQLException {
      this.table = table;
      transaction = openHeldTransaction("LOCK TABLE " + table + " IN SHARE MODE");
    }

    private void releaseOnceBothWait() throws SQLException {
      transaction.rollbackOnceWaiting("%insert into%" + table + "%", 2);
    }

    @Override
    public void close() throws SQLException {
      transaction.close();
    }
  }

  // Another server instance's transaction, open on its own connection until the test ends it.
  private HeldTransaction openHeldTransaction(String sql, Object... parameters)
      throws SQLException {
    var connection = dataSource.getConnection();
    try {
      connection.setAutoCommit(false);
      try (var actor =
              connection.prepareStatement("SELECT set_config('streamarr.actor_id', ?, true)");
          var statement = connection.prepareStatement(sql)) {
        actor.setString(1, SystemActor.ID.toString());
        actor.execute();
        for (var index = 0; index < parameters.length; index++) {
          statement.setObject(index + 1, parameters[index]);
        }

        statement.execute();
      }

      return new HeldTransaction(connection, PostgresLockTestSupport.backendPid(connection));
    } catch (SQLException | RuntimeException failure) {
      connection.close();
      throw failure;
    }
  }

  private record HeldTransaction(Connection connection, int holder) implements AutoCloseable {

    private void commitOnceWaiting(String queryPattern, int waiters) throws SQLException {
      try {
        awaitWaiters(queryPattern, waiters);
      } catch (RuntimeException waitersNeverCame) {
        connection.rollback();
        throw waitersNeverCame;
      }

      connection.commit();
    }

    private void rollbackOnceWaiting(String queryPattern, int waiters) throws SQLException {
      try {
        awaitWaiters(queryPattern, waiters);
      } finally {
        connection.rollback();
      }
    }

    private void awaitWaiters(String queryPattern, int waiters) {
      await()
          .atMost(BOUND)
          .until(() ->
              PostgresLockTestSupport.waitersBehind(connection, holder, queryPattern) == waiters);
    }

    @Override
    public void close() throws SQLException {
      try {
        connection.rollback();
      } finally {
        connection.close();
      }
    }
  }
}
