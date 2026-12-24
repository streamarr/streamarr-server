package com.streamarr.server.services.library;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.ExternalAgentStrategy;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryBackend;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.SessionProgressFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.LibraryOperationDriver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

@Isolated
@Tag("IntegrationTest")
@DisplayName("Series Scanning Integration Tests")
class SeriesScanningIT extends AbstractScanningIntegrationTest {

  @Autowired private LibraryManagementService libraryManagementService;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private LibraryOperationDriver libraryOperationDriver;
  @Autowired private SessionProgressRepository sessionProgressRepository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private MeterRegistry meterRegistry;

  @TempDir Path tempDir;

  private AuthTestSupport.TestIdentity admin;

  @BeforeEach
  void cleanupDatabase() {
    wireMock.resetAll();
    mediaFileRepository.deleteAll();
    episodeRepository.deleteAll();
    seasonRepository.deleteAll();
    seriesRepository.deleteAll();
    libraryRepository.deleteAll();
  }

  @AfterEach
  void deleteAdmin() {
    if (admin != null) {
      authTestSupport.deleteIdentity(admin);
    }
  }

  @Test
  @DisplayName(
      "Should keep a library's series, episode file and resume position when another library"
          + " holding the series is removed")
  void
      shouldKeepLibrarysSeriesEpisodeFileAndResumePositionWhenAnotherLibraryHoldingTheSeriesIsRemoved()
          throws IOException {
    var removedLibrary = createSeriesLibrary(tempDir.resolve("removed"));
    var keptLibrary = createSeriesLibrary(tempDir.resolve("kept"));
    createSeriesFile("removed/Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");
    var keptFile = createSeriesFile("kept/Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    scanEachToEnd(removedLibrary, keptLibrary);
    admin = authTestSupport.createAdminIdentity();
    var resumePosition = saveResumePosition(keptFile);

    var removal = removeLibrary(removedLibrary);

    assertThat(removal).isEqualTo(new Outcome.Accepted<>(removedLibrary.getId()));
    assertThat(libraryRepository.findById(removedLibrary.getId())).as("removed library").isEmpty();
    assertThat(sessionProgressRepository.findById(resumePosition))
        .as("resume position in the kept library's file")
        .isPresent();
    var keptSeries = onlySeriesIn(keptLibrary);
    assertThat(fileOf(keptFile).getMediaId()).isEqualTo(episodeIdOf(keptSeries, 1, 1));
  }

  @Test
  @DisplayName(
      "Should keep a library's episode under its own series when another library holding the"
          + " series without that season is removed")
  void shouldKeepLibrarysEpisodeUnderItsOwnSeriesWhenAnotherLibraryWithoutThatSeasonIsRemoved()
      throws IOException {
    var removedLibrary = createSeriesLibrary(tempDir.resolve("removed"));
    var keptLibrary = createSeriesLibrary(tempDir.resolve("kept"));
    createSeriesFile("removed/Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");
    var keptFile = createSeriesFile("kept/Breaking Bad", "Season 02", "breaking.bad.s02e01.mkv");
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    stubTmdbSeasonDetails("1396", 2, buildSeason2Response());
    scanEachToEnd(removedLibrary, keptLibrary);
    admin = authTestSupport.createAdminIdentity();

    var removal = removeLibrary(removedLibrary);

    assertThat(removal).isEqualTo(new Outcome.Accepted<>(removedLibrary.getId()));
    assertThat(libraryRepository.findById(removedLibrary.getId())).as("removed library").isEmpty();
    var keptFileEpisodeId = fileOf(keptFile).getMediaId();
    assertThat(episodeRepository.findById(keptFileEpisodeId))
        .as("episode of the kept library's file")
        .isPresent();
    var keptSeries = onlySeriesIn(keptLibrary);
    assertThat(keptFileEpisodeId).isEqualTo(episodeIdOf(keptSeries, 2, 1));
  }

  @Test
  @DisplayName(
      "Should keep another library's file and resume position when a library whose folder holds"
          + " that file is removed")
  void shouldKeepAnotherLibrarysFileAndResumePositionWhenALibraryWhoseFolderHoldsThatFileIsRemoved()
      throws IOException {
    var outerLibrary = createSeriesLibrary(tempDir.resolve("outer"));
    var innerLibrary = createSeriesLibrary(tempDir.resolve("outer/inner"));
    createSeriesFile("outer/inner/Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    scanEachToEnd(innerLibrary);
    var unmatchedFile =
        saveFileThatFailedMatching(
            innerLibrary,
            createSeriesFile("outer/inner/Breaking Bad", "Season 01", "breaking.bad.s01e02.mkv"));
    libraryOperationDriver.scanToEnd(outerLibrary.getId());
    admin = authTestSupport.createAdminIdentity();
    var resumePosition = saveResumePosition(unmatchedFile);

    var removal = removeLibrary(outerLibrary);

    assertThat(removal).isEqualTo(new Outcome.Accepted<>(outerLibrary.getId()));
    assertThat(libraryRepository.findById(outerLibrary.getId())).as("removed library").isEmpty();
    assertThat(sessionProgressRepository.findById(resumePosition))
        .as("resume position in the inner library's file")
        .isPresent();
    assertThat(fileOf(unmatchedFile).getLibraryId()).isEqualTo(innerLibrary.getId());
  }

  @ParameterizedTest
  @CsvSource({"B/Breaking Bad", "B/Breaking Bad (2008)"})
  @DisplayName("Should keep a grouped series together when a scan and watcher find untitled files")
  void shouldKeepGroupedSeriesTogetherWhenScanAndWatcherFindUntitledFiles(String show)
      throws IOException {
    var library = createSeriesLibrary();
    var numbered = createSeriesFile(show, "Season 01", "S01E02.mkv");
    var named = createSeriesFile(show, "Season 01", "Breaking.Bad.S01E01.mkv");
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    stubTmdbSearchEmpty("B");

    scanEachToEnd(library);
    var later = createSeriesFile(show, "Season 01", "S01E03.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), later);

    var series = onlySeriesIn(library);
    assertThat(fileOf(named).getMediaId()).isEqualTo(episodeIdOf(series, 1, 1));
    assertThat(fileOf(numbered).getMediaId()).isEqualTo(episodeIdOf(series, 1, 2));
    assertThat(fileOf(later).getMediaId()).isEqualTo(episodeIdOf(series, 1, 3));
  }

  @Test
  @DisplayName("Should create series, season, and all episodes when processing new file")
  void shouldCreateSeriesSeasonAndAllEpisodesWhenProcessingNewFile() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");

    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seriesRepository.findAll()).hasSize(1);
    var series = seriesRepository.findAll().getFirst();
    assertThat(series.getTitle()).isEqualTo("Breaking Bad");

    assertThat(seasonRepository.findAll()).hasSize(1);
    var season = seasonRepository.findAll().getFirst();
    assertThat(season.getSeasonNumber()).isEqualTo(1);
    assertThat(season.getTitle()).isEqualTo("Season 1");

    var episodes = episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId());
    assertThat(episodes).hasSize(7);
    assertThat(episodes).extracting("episodeNumber").containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);

    var ep1 = episodeRepository.findBySeasonIdAndEpisodeNumber(season.getId(), 1);
    assertThat(ep1).isPresent();
    assertThat(mediaFile.get().getMediaId()).isEqualTo(ep1.get().getId());
  }

  @Test
  @DisplayName("Should reuse existing series and attach file to pre-created episode")
  void shouldReuseExistingSeriesAndAttachFileToPreCreatedEpisode() throws IOException {
    var library = createSeriesLibrary();
    var file1 = createSeriesFile("Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");
    var file2 = createSeriesFile("Breaking Bad", "Season 01", "breaking.bad.s01e02.mkv");

    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());

    libraryManagementService.processDiscoveredFile(library.getId(), file1);
    libraryManagementService.processDiscoveredFile(library.getId(), file2);

    assertThat(seriesRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll()).hasSize(1);

    var season = seasonRepository.findAll().getFirst();
    assertThat(episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId())).hasSize(7);

    var mediaFiles = mediaFileRepository.findByLibraryId(library.getId());
    assertThat(mediaFiles).hasSize(2).allMatch(mf -> mf.getStatus() == MediaFileStatus.MATCHED);

    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/tv/1396")));
    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/tv/1396/season/1")));
  }

  @Test
  @DisplayName("Should create new season with episodes when file for unseen season appears")
  void shouldCreateNewSeasonWithEpisodesWhenFileForUnseenSeasonAppears() throws IOException {
    var library = createSeriesLibrary();
    var file1 = createSeriesFile("Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");
    var file2 = createSeriesFile("Breaking Bad", "Season 02", "breaking.bad.s02e01.mkv");

    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    stubTmdbSeasonDetails("1396", 2, buildSeason2Response());

    libraryManagementService.processDiscoveredFile(library.getId(), file1);
    libraryManagementService.processDiscoveredFile(library.getId(), file2);

    assertThat(seriesRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll()).hasSize(2);

    var seasons = seasonRepository.findAll();
    assertThat(seasons).extracting("seasonNumber").containsExactlyInAnyOrder(1, 2);

    var season1 = seasons.stream().filter(s -> s.getSeasonNumber() == 1).findFirst().orElseThrow();
    var season2 = seasons.stream().filter(s -> s.getSeasonNumber() == 2).findFirst().orElseThrow();
    assertThat(episodeRepository.findBySeasonIdOrderByEpisodeNumber(season1.getId())).hasSize(7);
    assertThat(episodeRepository.findBySeasonIdOrderByEpisodeNumber(season2.getId())).hasSize(2);
  }

  @Test
  @DisplayName("Should mark file as parsing failed when episode cannot be parsed")
  void shouldMarkFileAsParsingFailedWhenEpisodeCannotBeParsed() throws IOException {
    var library = createSeriesLibrary();
    var seriesDir = tempDir.resolve("NoPattern");
    Files.createDirectories(seriesDir);
    var file = seriesDir.resolve("random-noise.mkv");
    Files.createFile(file);

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.METADATA_PARSING_FAILED);
  }

  @Test
  @DisplayName("Should mark metadata not found when TMDB returns no results")
  void shouldMarkMetadataNotFoundWhenTmdbReturnsNoResults() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Unknown Show", "Season 01", "unknown.show.s01e01.mkv");

    stubTmdbSearchEmpty("Unknown Show");

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
  }

  @Test
  @DisplayName("Should mark metadata unavailable when TMDB search returns server error")
  void shouldMarkMetadataUnavailableWhenTmdbSearchReturnsServerError() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Slow Show", "Season 01", "slow.show.s01e01.mkv");
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .willReturn(
                aResponse()
                    .withStatus(500)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "status_message": "Internal error.",
                          "success": false,
                          "status_code": 11
                        }
                        """)));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString()))
        .get()
        .extracting(MediaFile::getStatus)
        .isEqualTo(MediaFileStatus.METADATA_UNAVAILABLE);
  }

  @Test
  @DisplayName(
      "Should keep the earliest episode date when the first scan finds another nested release")
  void shouldKeepTheEarliestEpisodeDateWhenTheFirstScanFindsAnotherNestedRelease()
      throws IOException {
    var library = createSeriesLibrary();
    var firstModified = Instant.parse("2015-01-01T00:00:00Z");
    var release = "Breaking.Bad.S01E01.1080p.WEB-DL-GRP";
    var file = createSeriesFile("Breaking Bad (2008)", "Season 01/" + release, release + ".mkv");
    Files.setLastModifiedTime(file, FileTime.from(firstModified));
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    var episodeFile = fileOf(file);
    assertThat(episodeFile.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
    var series = onlySeriesIn(library);
    assertThat(series.getAddedAt()).isEqualTo(firstModified);
    var episodeId = episodeIdOf(series, 1, 1);
    assertThat(episodeFile.getMediaId()).isEqualTo(episodeId);

    var earliest = Instant.parse("2012-03-04T05:06:07Z");
    var olderRelease = "Breaking.Bad.S01E01.720p.WEB-DL-GRP";
    var olderFile =
        createSeriesFile("Breaking Bad (2008)", "Season 01/" + olderRelease, olderRelease + ".mkv");
    Files.setLastModifiedTime(olderFile, FileTime.from(earliest));
    scanEachToEnd(library);

    assertThat(fileOf(olderFile).getMediaId()).isEqualTo(episodeId);
    assertThat(episodeRepository.findById(episodeId).orElseThrow().getAddedAt())
        .isEqualTo(earliest);
    assertThat(onlySeriesIn(library).getAddedAt()).isEqualTo(earliest);
  }

  @Test
  @DisplayName("Should resolve series name from directory structure rather than filename")
  void shouldResolveSeriesNameFromDirectoryStructure() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("The Wire", "Season 01", "the.wire.s01e01.mkv");

    stubTmdbSearch("The Wire", "1438", "The Wire");
    stubTmdbSeriesMetadata("1438");
    stubTmdbSeasonDetails("1438", 1, buildMinimalSeasonResponse(1, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/search/tv")).withQueryParam("query", equalTo("The Wire")));

    assertThat(seriesRepository.findAll()).hasSize(1);
  }

  @Test
  @DisplayName("Should use season folder number over filename season number")
  void shouldUseSeasonFolderNumberOverFilenameSeasonNumber() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Show", "Season 03", "show.s02e01.mkv");

    stubTmdbSearch("Show", "9999", "Show");
    stubTmdbSeriesMetadata("9999");
    stubTmdbSeasonDetails("9999", 3, buildMinimalSeasonResponse(3, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seasonRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll().getFirst().getSeasonNumber()).isEqualTo(3);
  }

  @Test
  @DisplayName("Should default to season 1 when no season info available")
  void shouldDefaultToSeason1WhenNoSeasonInfoAvailable() throws IOException {
    var library = createSeriesLibrary();
    var seriesDir = tempDir.resolve("Firefly");
    Files.createDirectories(seriesDir);
    var file = seriesDir.resolve("firefly.s01e01.mkv");
    Files.createFile(file);

    stubTmdbSearch("Firefly", "1437", "Firefly");
    stubTmdbSeriesMetadata("1437");
    stubTmdbSeasonDetails("1437", 1, buildMinimalSeasonResponse(1, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seasonRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll().getFirst().getSeasonNumber()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should match series when folder name contains external ID tag")
  void shouldMatchSeriesWhenFolderNameContainsExternalIdTag() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Hilda (2018) [imdb-tt6385540]", "Season 01", "hilda.s01e06.mkv");

    stubTmdbSearch("Hilda", "68488", "Hilda");
    stubTmdbSeriesMetadata("68488", "Hilda");
    stubTmdbSeasonDetails("68488", 1, buildMinimalSeasonResponse(1, 6));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seriesRepository.findAll()).hasSize(1);
    var series = seriesRepository.findAll().getFirst();
    assertThat(series.getTitle()).isEqualTo("Hilda");

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @Test
  @DisplayName("Should keep the file playable with a reason when TMDB omits its episode")
  void shouldKeepTheFilePlayableWithAReasonWhenTmdbOmitsItsEpisode() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Breaking Bad", "Season 01", "breaking.bad.s01e99.mkv");

    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    var mediaFile = fileOf(file);
    assertThat(mediaFile.getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    var episodeId = episodeIdOf(onlySeriesIn(library), 1, 99);
    assertThat(mediaFile.getMediaId()).isEqualTo(episodeId);
    var episode = episodeRepository.findById(episodeId).orElseThrow();
    assertThat(episode.getListing()).isEqualTo(EpisodeListing.NOT_LISTED);
    assertThat(episode.getTitle()).isEqualTo("Episode 99");
    assertThat(episode.getOverview()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"S01E02.mkv", "Breaking Bad - 2008-01-27.mkv"})
  @DisplayName("Should match a newly listed episode when the stored season predates it")
  void shouldMatchANewlyListedEpisodeWhenTheStoredSeasonPredatesIt(String filename)
      throws IOException {
    var library = createSeriesLibrary();
    var first = createSeriesFile("Breaking Bad", "Season 01", "S01E01.mkv");
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadataWithSeasons(
        "1396",
        "Breaking Bad",
        """
        [{"id": 3572, "season_number": 1, "name": "Season 1", "air_date": "2008-01-20", "episode_count": 2}]
        """);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryManagementService.processDiscoveredFile(library.getId(), first);

    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    var next = createSeriesFile("Breaking Bad", "Season 01", filename);
    scanEachToEnd(library);

    var found = fileOf(next);
    assertThat(found.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
    var episode = episodeRepository.findById(found.getMediaId()).orElseThrow();
    assertThat(episode.getTitle()).isEqualTo("Cat's in the Bag...");
    assertThat(episode.getOverview()).isEqualTo("Walt and Jesse attempt to tie up loose ends.");
  }

  @Test
  @DisplayName("Should leave other episodes alone when the watcher discovers an unlisted number")
  void shouldLeaveOtherEpisodesAloneWhenTheWatcherDiscoversAnUnlistedNumber() throws IOException {
    var library = createSeriesLibrary();
    var pilot = createSeriesFile("Breaking Bad", "Season 01", "S01E01.mkv");
    stubFirstSeasonSummary(2);
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    libraryManagementService.processDiscoveredFile(library.getId(), pilot);
    var pilotId = fileOf(pilot).getMediaId();

    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    var extra = createSeriesFile("Breaking Bad", "Season 01", "S01E10.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), extra);

    assertThat(fileOf(extra).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    assertThat(episodeRepository.findById(pilotId).orElseThrow().getTitle()).isEqualTo("Pilot");
  }

  @Test
  @DisplayName("Should keep a new file playable when TMDB no longer lists its stored season")
  void shouldKeepANewFilePlayableWhenTmdbNoLongerListsItsStoredSeason() throws IOException {
    var library = createSeriesLibrary();
    var first = createSeriesFile("Breaking Bad", "Season 01", "S01E01.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryManagementService.processDiscoveredFile(library.getId(), first);
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1")).willReturn(aResponse().withStatus(404)));

    var second = createSeriesFile("Breaking Bad", "Season 01", "S01E02 - The Crossing.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), second);

    var found = fileOf(second);
    assertThat(found.getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    assertThat(found.getMediaId()).isEqualTo(episodeIdOf(onlySeriesIn(library), 1, 2));
    assertThat(episodeRepository.findById(found.getMediaId()).orElseThrow().getTitle())
        .isEqualTo("The Crossing");
    assertThat(fileOf(first).getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @Test
  @DisplayName("Should skip the legacy check when the series has no TMDB identifier")
  void shouldSkipTheLegacyCheckWhenTheSeriesHasNoTmdbIdentifier() throws IOException {
    var library = createSeriesLibrary();
    var original = legacyFile(library);
    var series = seriesRepository.findWithExternalIdsByLibrary_Id(library.getId()).getFirst();
    series.getExternalIds().stream()
        .filter(id -> id.getExternalSourceType() == ExternalSourceType.TMDB)
        .findFirst()
        .orElseThrow()
        .setExternalSourceType(ExternalSourceType.TVDB);
    seriesRepository.saveAndFlush(series);
    var ignored = scanReports("ignored");

    scanEachToEnd(library);

    assertThat(scanReports("ignored") - ignored).isEqualTo(1);
    assertThat(episodeRepository.findById(fileOf(original).getMediaId()).orElseThrow().getListing())
        .isEqualTo(EpisodeListing.UNCHECKED);
  }

  private enum LegacyCheck {
    SCAN,
    REFRESH,
    WATCHER
  }

  @ParameterizedTest
  @EnumSource(LegacyCheck.class)
  @DisplayName("Should repair only legacy placeholders when TMDB lists a season without episodes")
  void shouldRepairOnlyLegacyPlaceholdersWhenTmdbListsASeasonWithoutEpisodes(LegacyCheck check)
      throws IOException {
    var library = createSeriesLibrary();
    var original = legacyFile(library);
    var pilot = createSeriesFile("Breaking Bad", "Season 01", "S01E01.mkv");
    libraryManagementService.processDiscoveredFile(library.getId(), pilot);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 0));

    switch (check) {
      case SCAN -> scanEachToEnd(library);
      case REFRESH -> libraryOperationDriver.refreshToEnd(library.getId());
      case WATCHER -> {
        var version = createSeriesFile("Breaking Bad", "Season 01", "S01E10.1080p.mkv");
        libraryManagementService.processDiscoveredFile(library.getId(), version);
        assertThat(fileOf(version).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
        assertThat(fileOf(version).getMediaId()).isEqualTo(fileOf(original).getMediaId());
      }
    }

    assertThat(fileOf(original).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    assertThat(fileOf(pilot).getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @ParameterizedTest
  @CsvSource({"SCAN, false", "REFRESH, false", "REFRESH, true"})
  @DisplayName(
      "Should repair the legacy file and attach another version when TMDB removes the season")
  void shouldRepairTheLegacyFileAndAttachAnotherVersionWhenTmdbRemovesTheSeason(
      LibraryOperationKind operation, boolean omittedFromSummary) throws IOException {
    var library = createSeriesLibrary();
    var original = legacyFile(library);
    var episode = episodeRepository.findById(fileOf(original).getMediaId()).orElseThrow();
    if (omittedFromSummary) {
      stubTmdbSeriesMetadataWithSeasons("1396", "Breaking Bad", "[]");
    } else {
      wireMock.stubFor(
          get(urlPathEqualTo("/tv/1396/season/1")).willReturn(aResponse().withStatus(404)));
    }

    var version = createSeriesFile("Breaking Bad", "Season 01", "S01E10 - The Crossing.mkv");

    switch (operation) {
      case SCAN -> scanEachToEnd(library);
      case REFRESH -> {
        libraryOperationDriver.refreshToEnd(library.getId());
        assertThat(fileOf(original).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
        libraryManagementService.processDiscoveredFile(library.getId(), version);
      }
    }

    assertThat(List.of(fileOf(original), fileOf(version)))
        .allSatisfy(file -> {
          assertThat(file.getMediaId()).isEqualTo(episode.getId());
          assertThat(file.getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
        });
    var repaired = episodeRepository.findById(episode.getId()).orElseThrow();
    assertThat(repaired.getListing()).isEqualTo(EpisodeListing.NOT_LISTED);
    assertThat(repaired.getTitle()).isEqualTo("The Crossing");
  }

  @Test
  @DisplayName("Should match every version when refresh finds the episode on TMDB")
  void shouldMatchEveryVersionWhenRefreshFindsTheEpisodeOnTmdb() throws IOException {
    var library = createSeriesLibrary();
    var first = createSeriesFile("Breaking Bad", "Season 01", "S01E02 - Early Title.mkv");
    var second = createSeriesFile("Breaking Bad", "Season 01", "S01E02.1080p.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryManagementService.processDiscoveredFile(library.getId(), first);
    libraryManagementService.processDiscoveredFile(library.getId(), second);
    var original = fileOf(first);
    assertThat(original.getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);

    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    libraryOperationDriver.refreshToEnd(library.getId());

    var episode = episodeRepository.findById(original.getMediaId()).orElseThrow();
    assertThat(episode.getTitle()).isEqualTo("Cat's in the Bag...");
    assertThat(episode.getOverview()).isEqualTo("Walt and Jesse attempt to tie up loose ends.");
    assertThat(episode.getAirDate()).isEqualTo("2008-01-27");
    assertThat(episode.getListing()).isEqualTo(EpisodeListing.LISTED);
    assertThat(List.of(fileOf(first), fileOf(second)))
        .allSatisfy(file -> {
          assertThat(file.getMediaId()).isEqualTo(original.getMediaId());
          assertThat(file.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
        });
  }

  @ParameterizedTest
  @EnumSource(LibraryOperationKind.class)
  @DisplayName("Should repair legacy placeholders when revisiting a season")
  void shouldRepairLegacyPlaceholdersWhenRevisitingASeason(LibraryOperationKind operation)
      throws IOException {
    var library = createSeriesLibrary();
    var path = createSeriesFile("Breaking Bad", "Season 01", "S01E10 - The Crossing.mkv");
    var listed = createSeriesFile("Breaking Bad", "Season 01", "S01E01.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails(
        "1396",
        1,
        """
        {"id": 3572, "season_number": 1, "name": "Season 1",
         "episodes": [{"id": 62085, "episode_number": 1, "name": "Episode 1"}]}
        """);
    libraryManagementService.processDiscoveredFile(library.getId(), listed);
    var season = seasonRepository.findAll().getFirst();
    var sparse = episodeRepository.findById(fileOf(listed).getMediaId()).orElseThrow();
    sparse.setListing(EpisodeListing.UNCHECKED);
    episodeRepository.saveAndFlush(sparse);
    var legacy =
        episodeRepository.saveAndFlush(
            Episode.builder()
                .season(season)
                .library(library)
                .episodeNumber(10)
                .title("Episode 10")
                .build());
    mediaFileRepository.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .filepathUri(FilepathCodec.encode(path))
            .filename(path.getFileName().toString())
            .mediaId(legacy.getId())
            .status(MediaFileStatus.MATCHED)
            .build());

    switch (operation) {
      case SCAN -> {
        var latency = scanReports("latency");
        var ignored = scanReports("ignored");
        scanEachToEnd(library);
        assertThat(scanReports("latency") - latency).isEqualTo(1);
        assertThat(scanReports("ignored") - ignored).isEqualTo(1);
      }
      case REFRESH -> libraryOperationDriver.refreshToEnd(library.getId());
    }

    assertThat(fileOf(path).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    assertThat(fileOf(path).getMediaId()).isEqualTo(legacy.getId());
    var repaired = episodeRepository.findById(legacy.getId()).orElseThrow();
    assertThat(repaired.getListing()).isEqualTo(EpisodeListing.NOT_LISTED);
    assertThat(repaired.getTitle()).isEqualTo("The Crossing");
    assertThat(fileOf(listed).getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 503})
  @DisplayName("Should finish the scan when a legacy episode check fails")
  void shouldFinishTheScanWhenALegacyEpisodeCheckFails(int responseStatus) throws IOException {
    var library = createSeriesLibrary();
    var path = createSeriesFile("Breaking Bad", "Season 01", "S01E01.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails(
        "1396",
        1,
        """
        {"id": 3572, "season_number": 1, "name": "Season 1",
         "episodes": [{"id": 62085, "episode_number": 1, "name": "Episode 1"}]}
        """);
    libraryManagementService.processDiscoveredFile(library.getId(), path);
    var legacy = episodeRepository.findById(fileOf(path).getMediaId()).orElseThrow();
    legacy.setListing(EpisodeListing.UNCHECKED);
    episodeRepository.saveAndFlush(legacy);
    stubFailedSeasonCheck(responseStatus);
    var drops = scanReports("drop");

    scanEachToEnd(library);

    assertThat(scanReports("drop") - drops).isEqualTo(1);
    assertThat(libraryRepository.findById(library.getId()).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.HEALTHY);
    assertThat(fileOf(path).getMediaId()).isEqualTo(legacy.getId());
    assertThat(episodeRepository.findById(legacy.getId()).orElseThrow().getListing())
        .isEqualTo(EpisodeListing.UNCHECKED);
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 503})
  @DisplayName("Should keep another version playable when the legacy season check fails")
  void shouldKeepAnotherVersionPlayableWhenTheLegacySeasonCheckFails(int responseStatus)
      throws IOException {
    var library = createSeriesLibrary();
    var original = legacyFile(library);
    var episodeId = fileOf(original).getMediaId();
    stubFailedSeasonCheck(responseStatus);
    var version = createSeriesFile("Breaking Bad", "Season 01", "S01E10.1080p.mkv");

    libraryManagementService.processDiscoveredFile(library.getId(), version);

    assertThat(fileOf(version).getMediaId()).isEqualTo(episodeId);
    assertThat(episodeRepository.findById(episodeId).orElseThrow().getListing())
        .isEqualTo(EpisodeListing.UNCHECKED);
  }

  @Test
  @DisplayName("Should repair a legacy placeholder when its file was renamed before the scan")
  void shouldRepairALegacyPlaceholderWhenItsFileWasRenamedBeforeTheScan() throws IOException {
    var library = createSeriesLibrary();
    var original = legacyFile(library);
    var legacy = episodeRepository.findById(fileOf(original).getMediaId()).orElseThrow();
    var renamed = Files.move(original, original.resolveSibling("S01E10 - The Crossing.mkv"));

    scanEachToEnd(library);

    var found = fileOf(renamed);
    assertThat(found.getMediaId()).isEqualTo(legacy.getId());
    assertThat(found.getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    assertThat(episodeRepository.findById(legacy.getId()).orElseThrow().getTitle())
        .isEqualTo("The Crossing");
  }

  @ParameterizedTest
  @ValueSource(strings = {"S01E10.2160p.mkv", "S01E10.ABC.WEB-DL.mkv"})
  @DisplayName("Should keep the filename title when only one version names an unlisted episode")
  void shouldKeepTheFilenameTitleWhenOnlyOneVersionNamesAnUnlistedEpisode(String otherVersion)
      throws IOException {
    var library = createSeriesLibrary();
    var first = createSeriesFile("Breaking Bad", "Season 01", otherVersion);
    var named = createSeriesFile("Breaking Bad", "Season 01", "S01E10 - The Crossing.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryManagementService.processDiscoveredFile(library.getId(), first);
    var episodeId = fileOf(first).getMediaId();

    libraryManagementService.processDiscoveredFile(library.getId(), named);

    assertThat(episodeRepository.findById(episodeId).orElseThrow().getTitle())
        .isEqualTo("The Crossing");
    scanEachToEnd(library);
    assertThat(fileOf(first).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    libraryOperationDriver.refreshToEnd(library.getId());
    assertThat(episodeRepository.findById(episodeId).orElseThrow().getTitle())
        .isEqualTo("The Crossing");
    assertThat(fileOf(named).getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
  }

  @ParameterizedTest
  @CsvSource({
    "Season 1 - The Beginning, 10 The Crossing.mkv, The Crossing",
    "'', 1001.mkv, Episode 1001"
  })
  @DisplayName("Should keep the discovered title when a refresh reads the filename again")
  void shouldKeepTheDiscoveredTitleWhenARefreshReadsTheFilenameAgain(
      String seasonFolder, String filename, String title) throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Breaking Bad", seasonFolder, filename);
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryManagementService.processDiscoveredFile(library.getId(), file);
    var episodeId = fileOf(file).getMediaId();
    assertThat(episodeRepository.findById(episodeId).orElseThrow().getTitle()).isEqualTo(title);

    libraryOperationDriver.refreshToEnd(library.getId());

    assertThat(episodeRepository.findById(episodeId).orElseThrow().getTitle()).isEqualTo(title);
  }

  @Test
  @DisplayName("Should keep the alphabetically first title when unlisted versions disagree")
  void shouldKeepTheAlphabeticallyFirstTitleWhenUnlistedVersionsDisagree() throws IOException {
    var library = createSeriesLibrary();
    var west = createSeriesFile("Breaking Bad", "Season 01", "S01E10 - West.mkv");
    var east = createSeriesFile("Breaking Bad", "Season 01", "S01E10 - East.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), west);
    libraryManagementService.processDiscoveredFile(library.getId(), east);

    var episodeId = fileOf(west).getMediaId();
    assertThat(episodeRepository.findById(episodeId).orElseThrow().getTitle()).isEqualTo("East");
    libraryOperationDriver.refreshToEnd(library.getId());
    assertThat(episodeRepository.findById(episodeId).orElseThrow().getTitle()).isEqualTo("East");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"id\": 3572, \"season_number\": 1, \"name\": \"Season 1\"}",
        "{\"id\": 3572, \"season_number\": 1, \"name\": \"Season 1\", \"episodes\": []}"
      })
  @DisplayName("Should preserve matches when a season refresh returns no episode data")
  void shouldPreserveMatchesWhenASeasonRefreshReturnsNoEpisodeData(String response)
      throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Breaking Bad", "Season 01", "S01E02.mkv");
    stubFirstSeasonSummary(2);
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    libraryManagementService.processDiscoveredFile(library.getId(), file);
    var episodeId = fileOf(file).getMediaId();

    stubTmdbSeasonDetails("1396", 1, response);
    libraryOperationDriver.refreshToEnd(library.getId());

    assertThat(fileOf(file).getStatus()).isEqualTo(MediaFileStatus.MATCHED);
    var episode = episodeRepository.findById(episodeId).orElseThrow();
    assertThat(episode.getListing()).isEqualTo(EpisodeListing.LISTED);
    assertThat(episode.getTitle()).isEqualTo("Cat's in the Bag...");
    assertThat(episode.getRuntime()).isEqualTo(49);
  }

  @Test
  @DisplayName("Should use the filename when refresh no longer lists an episode")
  void shouldUseTheFilenameWhenRefreshNoLongerListsAnEpisode() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Breaking Bad", "Season 01", "S01E02 - The Crossing.mkv");
    stubFirstSeasonSummary(2);
    stubTmdbSeasonDetails("1396", 1, buildSeason1Response());
    libraryManagementService.processDiscoveredFile(library.getId(), file);
    assertThat(fileOf(file).getStatus()).isEqualTo(MediaFileStatus.MATCHED);

    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryOperationDriver.refreshToEnd(library.getId());

    var unlisted = fileOf(file);
    assertThat(unlisted.getStatus()).isEqualTo(MediaFileStatus.EPISODE_NOT_LISTED);
    var episode = episodeRepository.findById(unlisted.getMediaId()).orElseThrow();
    assertThat(episode.getTitle()).isEqualTo("The Crossing");
    assertThat(episode.getOverview()).isNull();
    assertThat(episode.getAirDate()).isNull();
    assertThat(episode.getRuntime()).isNull();
  }

  @Test
  @DisplayName("Should match series when folder name contains TVDB external ID tag")
  void shouldMatchSeriesWhenFolderNameContainsTvdbExternalIdTag() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Hilda (2018) [tvdb-349517]", "Season 01", "hilda.s01e01.mkv");

    stubTmdbFindTvResult("349517", "tvdb_id", "68488", "Hilda");
    stubTmdbSeriesMetadata("68488", "Hilda");
    stubTmdbSeasonDetails("68488", 1, buildMinimalSeasonResponse(1, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seriesRepository.findAll()).hasSize(1);
    var series = seriesRepository.findAll().getFirst();
    assertThat(series.getTitle()).isEqualTo("Hilda");

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);

    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/find/349517"))
            .withQueryParam("external_source", equalTo("tvdb_id")));
  }

  @Test
  @DisplayName("Should resolve to sequential TMDB season number when folder uses year-based naming")
  void shouldResolveToSequentialTmdbSeasonNumberWhenFolderUsesYearBasedNaming() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("MythBusters", "Season 2012", "mythbusters.s2012e01.mkv");

    stubTmdbSearch("MythBusters", "1428", "MythBusters");
    stubTmdbSeriesMetadataWithSeasons(
        "1428",
        "MythBusters",
        """
        [
          {"id": 100, "season_number": 1, "name": "Season 1", "air_date": "2003-01-23", "episode_count": 14},
          {"id": 109, "season_number": 10, "name": "Season 10", "air_date": "2012-03-25", "episode_count": 18},
          {"id": 110, "season_number": 11, "name": "Season 11", "air_date": "2013-01-16", "episode_count": 18}
        ]
        """);
    stubTmdbSeasonDetails("1428", 10, buildMinimalSeasonResponse(10, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seriesRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll()).hasSize(1);
    var season = seasonRepository.findAll().getFirst();
    assertThat(season.getSeasonNumber()).isEqualTo(10);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @Test
  @DisplayName(
      "Should reuse cached season summaries when processing second file in same year-based season")
  void shouldReuseCachedSeasonSummariesForSecondFileInSameYearBasedSeason() throws IOException {
    var library = createSeriesLibrary();
    var file1 = createSeriesFile("MythBusters", "Season 2012", "mythbusters.s2012e01.mkv");
    var file2 = createSeriesFile("MythBusters", "Season 2012", "mythbusters.s2012e03.mkv");

    stubTmdbSearch("MythBusters", "1428", "MythBusters");
    stubTmdbSeriesMetadataWithSeasons(
        "1428",
        "MythBusters",
        """
        [
          {"id": 100, "season_number": 1, "name": "Season 1", "air_date": "2003-01-23", "episode_count": 14},
          {"id": 109, "season_number": 10, "name": "Season 10", "air_date": "2012-03-25", "episode_count": 18},
          {"id": 110, "season_number": 11, "name": "Season 11", "air_date": "2013-01-16", "episode_count": 18}
        ]
        """);
    stubTmdbSeasonDetails("1428", 10, buildMinimalSeasonResponse(10, 3));

    libraryManagementService.processDiscoveredFile(library.getId(), file1);
    libraryManagementService.processDiscoveredFile(library.getId(), file2);

    assertThat(seriesRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll().getFirst().getSeasonNumber()).isEqualTo(10);

    var mediaFiles = mediaFileRepository.findByLibraryId(library.getId());
    assertThat(mediaFiles).hasSize(2).allMatch(mf -> mf.getStatus() == MediaFileStatus.MATCHED);

    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/tv/1428")));
  }

  @Test
  @DisplayName("Should not attempt season fetch when year-based season cannot be resolved")
  void shouldNotAttemptSeasonFetchWhenYearBasedSeasonCannotBeResolved() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("SomeShow", "Season 2050", "someshow.s2050e01.mkv");

    stubTmdbSearch("SomeShow", "9999", "SomeShow");
    stubTmdbSeriesMetadataWithSeasons(
        "9999",
        "SomeShow",
        """
        [
          {"id": 200, "season_number": 1, "name": "Season 1", "air_date": "2020-01-15", "episode_count": 10}
        ]
        """);

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isNotEqualTo(MediaFileStatus.MATCHED);

    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/tv/9999/season/2050")));
  }

  @Test
  @DisplayName("Should not trigger year-based resolution when season number is sequential")
  void shouldNotTriggerYearBasedResolutionWhenSeasonNumberIsSequential() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Show", "Season 01", "show.s01e01.mkv");

    stubTmdbSearch("Show", "5555", "Show");
    stubTmdbSeriesMetadataWithSeasons(
        "5555",
        "Show",
        """
        [
          {"id": 300, "season_number": 1, "name": "Season 1", "air_date": "2020-01-15", "episode_count": 10}
        ]
        """);
    stubTmdbSeasonDetails("5555", 1, buildMinimalSeasonResponse(1, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seasonRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll().getFirst().getSeasonNumber()).isEqualTo(1);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);

    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/tv/5555")));
  }

  @Test
  @DisplayName("Should match date-only episode when TMDB air date lookup succeeds")
  void shouldMatchDateOnlyEpisodeWhenTmdbAirDateLookupSucceeds() throws IOException {
    var library = createSeriesLibrary();
    var showDir = tempDir.resolve("Jeopardy!");
    Files.createDirectories(showDir);
    var file = showDir.resolve("Jeopardy! - 2025-11-25.mkv");
    Files.createFile(file);

    stubTmdbSearch("Jeopardy!", "2141", "Jeopardy!");
    stubTmdbSeriesMetadataWithSeasons(
        "2141",
        "Jeopardy!",
        """
        [
          {"id": 500, "season_number": 42, "name": "Season 42", "air_date": "2025-09-08", "episode_count": 230}
        ]
        """);
    stubTmdbSeasonDetails(
        "2141",
        42,
        """
        {
          "id": 500,
          "name": "Season 42",
          "season_number": 42,
          "overview": "Season 42 of Jeopardy!",
          "episodes": [
            {"id": 80001, "episode_number": 55, "season_number": 42, "name": "Show #9955", "overview": "Episode 55.", "air_date": "2025-11-24", "runtime": 30},
            {"id": 80002, "episode_number": 56, "season_number": 42, "name": "Show #9956", "overview": "Episode 56.", "air_date": "2025-11-25", "runtime": 30},
            {"id": 80003, "episode_number": 57, "season_number": 42, "name": "Show #9957", "overview": "Episode 57.", "air_date": "2025-11-26", "runtime": 30}
          ]
        }
        """);

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seriesRepository.findAll()).hasSize(1);
    assertThat(seasonRepository.findAll()).hasSize(1);

    var season = seasonRepository.findAll().getFirst();
    assertThat(season.getSeasonNumber()).isEqualTo(42);

    var ep56 = episodeRepository.findBySeasonIdAndEpisodeNumber(season.getId(), 56);
    assertThat(ep56).isPresent();

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
    assertThat(mediaFile.get().getMediaId()).isEqualTo(ep56.get().getId());
  }

  @Test
  @DisplayName("Should mark metadata not found when no air date matches date-only file")
  void shouldMarkMetadataNotFoundWhenNoAirDateMatchesDateOnlyFile() throws IOException {
    var library = createSeriesLibrary();
    var showDir = tempDir.resolve("Daily Show");
    Files.createDirectories(showDir);
    var file = showDir.resolve("Daily Show - 2025-12-25.mkv");
    Files.createFile(file);

    stubTmdbSearch("Daily Show", "3000", "Daily Show");
    stubTmdbSeriesMetadataWithSeasons(
        "3000",
        "Daily Show",
        """
        [
          {"id": 600, "season_number": 1, "name": "Season 1", "air_date": "2025-01-01", "episode_count": 10}
        ]
        """);
    stubTmdbSeasonDetails(
        "3000",
        1,
        """
        {
          "id": 600,
          "name": "Season 1",
          "season_number": 1,
          "overview": "Season 1.",
          "episodes": [
            {"id": 90001, "episode_number": 1, "season_number": 1, "name": "Ep 1", "overview": ".", "air_date": "2025-01-06", "runtime": 30}
          ]
        }
        """);

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
  }

  @ParameterizedTest
  @CsvSource({"Harbor Lights, 101", "Harbor Lights (2008), 101", "Harbor Lights (2020), 102"})
  @DisplayName("Should use the folder year then TMDB order when series share a title")
  void shouldUseTheFolderYearThenTmdbOrderWhenSeriesShareATitle(String folder, String expectedId)
      throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile(folder, "Season 01", "Harbor Lights S01E01.ts");
    stubTmdbSearchMultipleResults(
        "Harbor Lights",
        """
        [
          {"id": 101, "name": "Harbor Lights", "first_air_date": "2008-01-20", "popularity": 5.0},
          {"id": 102, "name": "Harbor Lights", "first_air_date": "2020-03-15", "popularity": 500.0}
        ]
        """);
    for (var id : List.of("101", "102")) {
      stubTmdbSeriesMetadata(id, "Harbor Lights");
      stubTmdbSeasonDetails(id, 1, buildMinimalSeasonResponse(1, 1));
    }

    scanEachToEnd(library);

    var series = seriesRepository.findWithExternalIdsByLibrary_Id(library.getId()).getFirst();
    assertThat(series.getExternalIds())
        .filteredOn(id -> id.getExternalSourceType() == ExternalSourceType.TMDB)
        .extracting(ExternalIdentifier::getExternalId)
        .containsExactly(expectedId);
    var episodeFile = fileOf(file);
    assertThat(episodeFile.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
    assertThat(episodeFile.getMediaId()).isEqualTo(episodeIdOf(series, 1, 1));
  }

  @Test
  @DisplayName("Should select correct series when TMDB returns multiple results")
  void shouldSelectCorrectSeriesWhenTmdbReturnsMultipleResults() throws IOException {
    var library = createSeriesLibrary();
    var file = createSeriesFile("Breaking Bad", "Season 01", "breaking.bad.s01e01.mkv");

    stubTmdbSearchMultipleResults(
        "Breaking Bad",
        """
        [
          {
            "id": 9999,
            "name": "Breaking Point",
            "original_name": "Breaking Point",
            "first_air_date": "2008-03-15",
            "popularity": 5.0,
            "vote_count": 100,
            "vote_average": 6.0
          },
          {
            "id": 1396,
            "name": "Breaking Bad",
            "original_name": "Breaking Bad",
            "first_air_date": "2008-01-20",
            "popularity": 500.0,
            "vote_count": 10000,
            "vote_average": 8.9
          }
        ]
        """);
    stubTmdbSeriesMetadata("1396", "Breaking Bad");
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));

    libraryManagementService.processDiscoveredFile(library.getId(), file);

    assertThat(seriesRepository.findAll()).hasSize(1);
    var series = seriesRepository.findAll().getFirst();
    assertThat(series.getTitle()).isEqualTo("Breaking Bad");

    var mediaFile =
        mediaFileRepository.findFirstByFilepathUri(file.toAbsolutePath().toUri().toString());
    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);

    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/tv/1396")));
    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/tv/9999")));
  }

  @Test
  @DisplayName("Should match a decomposed series folder and preserve its filepath when scanning")
  void shouldMatchDecomposedSeriesFolderAndPreserveFilepathWhenScanning() throws IOException {
    var library = createSeriesLibrary();
    var title = "De\u0301ja\u0300 Vu";
    var filename = "E\u0301pisode S01E01.mkv";
    createSeriesFile(title, "Season 01", filename);
    stubTmdbSearchEmpty(title);
    stubTmdbSearch("Déjà Vu", "1396", "Déjà Vu");
    stubTmdbSeriesMetadata("1396", "Déjà Vu");
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));

    scanEachToEnd(library);

    assertThat(mediaFileRepository.findByLibraryId(library.getId()))
        .singleElement()
        .satisfies(file -> {
          assertThat(file.getFilename()).isEqualTo(filename);
          assertThat(file.getFilepathUri())
              .endsWith("/De%CC%81ja%CC%80%20Vu/Season%2001/E%CC%81pisode%20S01E01.mkv");
          assertThat(FilepathCodec.decode(file.getFilepathUri())).exists();
          assertThat(file.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
        });
    assertThat(seriesRepository.findByLibrary_Id(library.getId()))
        .extracting(Series::getTitle)
        .containsExactly("Déjà Vu");
  }

  // --- Helpers ---

  private void scanEachToEnd(Library... libraries) {
    startProbeScheduler();
    for (var library : libraries) {
      libraryOperationDriver.scanToEnd(library.getId());
    }
  }

  private Outcome<UUID, LibraryOperationRejection> removeLibrary(Library library) {
    return libraryManagementService.removeLibrary(
        authTestSupport.identityOf(admin), library.getId());
  }

  private UUID saveResumePosition(Path file) {
    return sessionProgressRepository
        .saveAndFlush(
            SessionProgressFixture.progressBuilder(admin.profile().getId(), fileOf(file).getId())
                .positionSeconds(1800)
                .build())
        .getId();
  }

  // The library found the file, but the metadata provider was unavailable while matching it.
  private Path saveFileThatFailedMatching(Library library, Path file) {
    mediaFileRepository.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .filepathUri(FilepathCodec.encode(file))
            .filename(file.getFileName().toString())
            .status(MediaFileStatus.METADATA_UNAVAILABLE)
            .failureReason(ItemFailureReason.TEMPORARY)
            .build());
    return file;
  }

  private MediaFile fileOf(Path file) {
    return mediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(file)).orElseThrow();
  }

  private Series onlySeriesIn(Library library) {
    var series = seriesRepository.findByLibrary_Id(library.getId());
    assertThat(series)
        .as("series in the library at %s", library.getFilepathUri())
        .extracting(Series::getTitle)
        .containsExactly("Breaking Bad");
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

  private Library createSeriesLibrary() throws IOException {
    return createSeriesLibrary(tempDir);
  }

  private Library createSeriesLibrary(Path root) throws IOException {
    Files.createDirectories(root);
    return libraryRepository.saveAndFlush(
        Library.builder()
            .name("TV Shows")
            .backend(LibraryBackend.LOCAL)
            .status(LibraryStatus.HEALTHY)
            .filepathUri(FilepathCodec.encode(root))
            .externalAgentStrategy(ExternalAgentStrategy.TMDB)
            .type(MediaType.SERIES)
            .build());
  }

  private Path createSeriesFile(String showDir, String seasonDir, String filename)
      throws IOException {
    var seasonPath = tempDir.resolve(showDir).resolve(seasonDir);
    Files.createDirectories(seasonPath);
    var file = seasonPath.resolve(filename);
    if (!Files.exists(file)) {
      Files.createFile(file);
    }
    return file;
  }

  private void stubTmdbSearch(String query, String tmdbId, String name) {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo(query))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "page": 1,
                          "results": [
                            {
                              "id": %s,
                              "name": "%s",
                              "original_name": "%s",
                              "first_air_date": "2008-01-20",
                              "popularity": 100.0,
                              "vote_count": 1000,
                              "vote_average": 8.5
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """
                            .formatted(tmdbId, name, name))));
  }

  private void stubTmdbFindTvResult(
      String externalId, String externalSource, String tmdbId, String name) {
    wireMock.stubFor(
        get(urlPathEqualTo("/find/" + externalId))
            .withQueryParam("external_source", equalTo(externalSource))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "tv_results": [
                            {
                              "id": %s,
                              "name": "%s",
                              "original_name": "%s",
                              "first_air_date": "2018-09-21",
                              "popularity": 50.0,
                              "vote_count": 500,
                              "vote_average": 8.0
                            }
                          ]
                        }
                        """
                            .formatted(tmdbId, name, name))));
  }

  private void stubTmdbSearchMultipleResults(String query, String resultsJson) {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo(query))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "page": 1,
                          "results": %s,
                          "total_results": 2,
                          "total_pages": 1
                        }
                        """
                            .formatted(resultsJson))));
  }

  private void stubTmdbSearchEmpty(String query) {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo(query))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "page": 1,
                          "results": [],
                          "total_results": 0,
                          "total_pages": 0
                        }
                        """)));
  }

  private void stubTmdbSeriesMetadata(String tmdbId) {
    stubTmdbSeriesMetadata(tmdbId, "Test Series");
  }

  private void stubTmdbSeriesMetadata(String tmdbId, String name) {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/" + tmdbId))
            .withQueryParam("append_to_response", equalTo("content_ratings,credits,external_ids"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": %s,
                          "name": "%s",
                          "original_name": "%s",
                          "first_air_date": "2008-01-20",
                          "overview": "Walter White, a New Mexico chemistry teacher, is diagnosed with Stage III cancer and given a prognosis of only two years left to live.",
                          "episode_run_time": [],
                          "genres": [
                            {"id": 18, "name": "Drama"},
                            {"id": 80, "name": "Crime"}
                          ],
                          "production_companies": [
                            {"id": 11073, "logo_path": "/wHs44fktdoj6c378ZbSWfzKsM2Z.png", "name": "Sony Pictures Television", "origin_country": "US"},
                            {"id": 33742, "logo_path": "/2jdh2sEa0R6y6uT0F7g0IgA2WO8.png", "name": "High Bridge Productions", "origin_country": "US"}
                          ],
                          "credits": {
                            "id": %s,
                            "cast": [
                              {"id": 17419, "adult": false, "gender": 2, "name": "Bryan Cranston", "original_name": "Bryan Cranston", "popularity": 7.13, "profile_path": "/npIIZJGSrcJIJ6yHdmbqO6Jzo5I.jpg", "character": "Walter White", "known_for_department": "Acting", "order": 0},
                              {"id": 84497, "adult": false, "gender": 2, "name": "Aaron Paul", "original_name": "Aaron Paul", "popularity": 3.69, "profile_path": "/8Ac9uuoYwZoYVAIJfRLzzLsGGJn.jpg", "character": "Jesse Pinkman", "known_for_department": "Acting", "order": 1}
                            ],
                            "crew": [
                              {"id": 66633, "adult": false, "gender": 2, "name": "Vince Gilligan", "original_name": "Vince Gilligan", "popularity": 2.85, "department": "Production", "job": "Executive Producer", "known_for_department": "Writing"}
                            ]
                          },
                          "content_ratings": {
                            "results": [
                              {"iso_3166_1": "US", "rating": "TV-MA", "descriptors": []}
                            ]
                          },
                          "external_ids": {
                            "imdb_id": "tt0903747",
                            "tvdb_id": 81189
                          }
                        }
                        """
                            .formatted(tmdbId, name, name, tmdbId))));
  }

  private void stubTmdbSeriesMetadataWithSeasons(String tmdbId, String name, String seasonsJson) {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/" + tmdbId))
            .withQueryParam("append_to_response", equalTo("content_ratings,credits,external_ids"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": %s,
                          "name": "%s",
                          "original_name": "%s",
                          "first_air_date": "2003-01-23",
                          "overview": "Test overview.",
                          "episode_run_time": [],
                          "genres": [],
                          "production_companies": [],
                          "seasons": %s,
                          "credits": {"id": %s, "cast": [], "crew": []},
                          "content_ratings": {"results": []},
                          "external_ids": {"imdb_id": "tt0383126", "tvdb_id": 73388}
                        }
                        """
                            .formatted(tmdbId, name, name, seasonsJson, tmdbId))));
  }

  private void stubFailedSeasonCheck(int responseStatus) {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
            .willReturn(
                aResponse()
                    .withStatus(responseStatus)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"id": 3572, "season_number": 1, "name": "Season 1", "air_date": "invalid"}
                        """)));
  }

  private Path legacyFile(Library library) throws IOException {
    var original = createSeriesFile("Breaking Bad", "Season 01", "S01E10.mkv");
    stubFirstSeasonSummary(1);
    stubTmdbSeasonDetails("1396", 1, buildMinimalSeasonResponse(1, 1));
    libraryManagementService.processDiscoveredFile(library.getId(), original);
    var stored = fileOf(original);
    var episode = episodeRepository.findById(stored.getMediaId()).orElseThrow();
    episode.setListing(EpisodeListing.UNCHECKED);
    episodeRepository.saveAndFlush(episode);
    stored.setStatus(MediaFileStatus.MATCHED);
    mediaFileRepository.saveAndFlush(stored);
    return original;
  }

  private double scanReports(String report) {
    return meterRegistry
        .find("streamarr.library.admission.reports")
        .tags("operation", "scan", "report", report)
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private void stubFirstSeasonSummary(int episodeCount) {
    stubTmdbSearch("Breaking Bad", "1396", "Breaking Bad");
    stubTmdbSeriesMetadataWithSeasons(
        "1396",
        "Breaking Bad",
        """
        [{"id": 3572, "season_number": 1, "name": "Season 1", "episode_count": %d}]
        """
            .formatted(episodeCount));
  }

  private void stubTmdbSeasonDetails(String tmdbId, int seasonNumber, String body) {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/" + tmdbId + "/season/" + seasonNumber))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)));
  }

  private String buildSeason1Response() {
    return """
    {
      "id": 3572,
      "name": "Season 1",
      "season_number": 1,
      "overview": "High school chemistry teacher Walter White's life is suddenly transformed by a dire medical diagnosis. Street-savvy former student Jesse Pinkman \\"teaches\\" Walter a new trade.",
      "poster_path": "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg",
      "air_date": "2008-01-20",
      "episodes": [
        {"id": 62085, "episode_number": 1, "season_number": 1, "name": "Pilot", "overview": "When an unassuming high school chemistry teacher discovers he has a rare form of lung cancer, he decides to team up with a former student and create a top of the line crystal meth in a used RV, to provide for his family once he is gone.", "still_path": "/88Z0fMP8a88EpQWMCs1593G0ngu.jpg", "air_date": "2008-01-20", "runtime": 59},
        {"id": 62086, "episode_number": 2, "season_number": 1, "name": "Cat's in the Bag...", "overview": "Walt and Jesse attempt to tie up loose ends.", "still_path": "/AbMoecO0ZZio0LcgeLxlzdyGs6X.jpg", "air_date": "2008-01-27", "runtime": 49},
        {"id": 62087, "episode_number": 3, "season_number": 1, "name": "...And the Bag's in the River", "overview": "Walter fights with Jesse over his drug use.", "still_path": "/2kBeBlxGqBOdWlKwzAxiwkfU5on.jpg", "air_date": "2008-02-10", "runtime": 49},
        {"id": 62088, "episode_number": 4, "season_number": 1, "name": "Cancer Man", "overview": "Walter finally tells his family that he has been stricken with cancer.", "still_path": "/2UbRgW6apE4XPzhHPA726wUFyaR.jpg", "air_date": "2008-02-17", "runtime": 49},
        {"id": 62089, "episode_number": 5, "season_number": 1, "name": "Gray Matter", "overview": "Walter and Skyler attend a former colleague's party.", "still_path": "/82G3wZgEvZLKcte6yoZJahUWBtx.jpg", "air_date": "2008-02-24", "runtime": 49},
        {"id": 62090, "episode_number": 6, "season_number": 1, "name": "Crazy Handful of Nothin'", "overview": "The side effects of chemo begin to plague Walt.", "still_path": "/rCCLuycNPL30W3BtuB8HafxEMYz.jpg", "air_date": "2008-03-02", "runtime": 49},
        {"id": 62091, "episode_number": 7, "season_number": 1, "name": "A No Rough Stuff Type Deal", "overview": "Walter accepts his new identity as a drug dealer after a PTA meeting.", "still_path": "/1dgFAsajUpUT7DLXgAxHb9GyXHH.jpg", "air_date": "2008-03-09", "runtime": 48}
      ]
    }
    """;
  }

  private String buildSeason2Response() {
    return """
    {
      "id": 3573,
      "name": "Season 2",
      "season_number": 2,
      "overview": "The second season.",
      "poster_path": "/poster2.jpg",
      "air_date": "2009-03-08",
      "episodes": [
        {"id": 62092, "episode_number": 1, "season_number": 2, "name": "Seven Thirty-Seven", "overview": "S2E1.", "still_path": "/s2still1.jpg", "air_date": "2009-03-08", "runtime": 47},
        {"id": 62093, "episode_number": 2, "season_number": 2, "name": "Grilled", "overview": "S2E2.", "still_path": "/s2still2.jpg", "air_date": "2009-03-15", "runtime": 48}
      ]
    }
    """;
  }

  private String buildMinimalSeasonResponse(int seasonNumber, int episodeCount) {
    var episodesBuilder = new StringBuilder("[");
    for (int i = 1; i <= episodeCount; i++) {
      if (i > 1) {
        episodesBuilder.append(",");
      }
      episodesBuilder.append(
          """
          {"id": %d, "episode_number": %d, "season_number": %d, "name": "Episode %d", "overview": "Episode %d.", "runtime": 45}
          """
              .formatted(70000 + i, i, seasonNumber, i, i));
    }
    episodesBuilder.append("]");

    return """
    {
      "id": %d,
      "name": "Season %d",
      "season_number": %d,
      "overview": "Season %d overview.",
      "episodes": %s
    }
    """
        .formatted(
            5000 + seasonNumber,
            seasonNumber,
            seasonNumber,
            seasonNumber,
            episodesBuilder.toString());
  }
}
