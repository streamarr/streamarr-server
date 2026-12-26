package com.streamarr.server.services;

import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.ImageServiceFixture.imageServiceBuilder;
import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static com.streamarr.server.fixtures.PaginationFixture.rowsFrom;
import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;
import static com.streamarr.server.fixtures.VisibleItemsFixture.everyItem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSource;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.metadata.Company;
import com.streamarr.server.domain.metadata.Genre;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.fakes.FakeDeletedItemRepository;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.fixtures.ArtworkFixture;
import com.streamarr.server.fixtures.CreditServiceFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.artwork.ArtworkRunSummary;
import com.streamarr.server.services.artwork.FinishedImageCounts;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.metadata.series.SeasonDetails;
import com.streamarr.server.services.parsers.show.EpisodePathMetadataParser;
import com.streamarr.server.services.parsers.show.regex.EpisodeRegexFixtures;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Series Service Tests")
class SeriesServiceTest {

  private FakeSeriesRepository seriesRepository;
  private FakeSeasonRepository seasonRepository;
  private FakeEpisodeRepository episodeRepository;
  private FakeImageRepository imageRepository;
  private FakeTmdbHttpService imageDownloader;
  private ArtworkFixture artwork;
  private ArtworkRequestService artworkRequestService;
  private ArtworkRun artworkRun;
  private SeriesService seriesService;
  private final AuthenticatedIdentity viewer = profileScopedBuilder().build();

  @BeforeEach
  void setUp() {
    seriesRepository = new FakeSeriesRepository();
    seasonRepository = new FakeSeasonRepository();
    episodeRepository = new FakeEpisodeRepository();
    imageRepository = new FakeImageRepository();
    imageDownloader = new FakeTmdbHttpService();
    imageDownloader.setImageData(createTestImage(600, 900));
    artwork =
        ArtworkFixture.builder()
            .imageRepository(imageRepository)
            .imageDownloader(imageDownloader)
            .build();
    artworkRequestService = artwork.artworkRequestService();
    artworkRun =
        artworkRequestService.openLibraryOperationRun(
            "scan", ImageRefreshMode.PRESERVE, UUID.randomUUID());
    var fileSystem = Jimfs.newFileSystem(Configuration.unix());
    var imageService =
        imageServiceBuilder().imageRepository(imageRepository).fileSystem(fileSystem).build();
    seriesService =
        SeriesService.builder()
            .seriesRepository(seriesRepository)
            .creditService(CreditServiceFixture.creditServiceBuilder().build())
            .librarySeriesList(new LibrarySeriesList(seriesRepository))
            .artworkRequestService(artworkRequestService)
            .imageService(imageService)
            .seasonRepository(seasonRepository)
            .episodeRepository(episodeRepository)
            .mediaFileRepository(new FakeMediaFileRepository())
            .episodeParser(new EpisodePathMetadataParser(new EpisodeRegexFixtures()))
            .events(_ -> {})
            .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), Clock.systemUTC()))
            .titleVisibility(everyTitleVisible())
            .build();
  }

  @AfterEach
  void tearDown() {
    artworkRun.close();
  }

  @Nested
  @DisplayName("Lookups")
  class Lookups {

    @Test
    @DisplayName("Should omit an episode without files when listing a season")
    void shouldOmitAnEpisodeWithoutFilesWhenListingASeason() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var available =
          episodeRepository.save(
              Episode.builder()
                  .episodeNumber(1)
                  .season(season)
                  .files(Set.of(MediaFile.builder().filepathUri("file:///episode.mkv").build()))
                  .build());
      episodeRepository.save(Episode.builder().episodeNumber(2).season(season).build());

      assertThat(seriesService.findEpisodes(season.getId())).containsExactly(available);
    }

    @Test
    @DisplayName("Should return season by ID")
    void shouldReturnSeasonById() {
      var series = seriesRepository.save(Series.builder().title("Breaking Bad").build());
      var season =
          seasonRepository.save(
              Season.builder().title("Season 1").seasonNumber(1).series(series).build());

      var result = seriesService.findSeasonById(viewer, season.getId());

      assertThat(result).contains(season);
    }

    @Test
    @DisplayName("Should return empty when season ID is unknown")
    void shouldReturnEmptyWhenSeasonIdIsUnknown() {
      var result = seriesService.findSeasonById(viewer, UUID.randomUUID());

      assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should return seasons ordered by season number when saved out of order")
    void shouldReturnSeasonsOrderedBySeasonNumberWhenSavedOutOfOrder() {
      var series = seriesRepository.save(Series.builder().title("Breaking Bad").build());
      seasonRepository.save(Season.builder().seasonNumber(2).series(series).build());
      seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());

      var result = seriesService.findSeasons(series.getId());

      assertThat(result).extracting(Season::getSeasonNumber).containsExactly(1, 2);
    }

    @Test
    @DisplayName("Should return episodes ordered by episode number when saved out of order")
    void shouldReturnEpisodesOrderedByEpisodeNumberWhenSavedOutOfOrder() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      episodeRepository.save(
          Episode.builder()
              .episodeNumber(2)
              .season(season)
              .files(Set.of(MediaFile.builder().filepathUri("file:///episode.mkv").build()))
              .build());
      episodeRepository.save(
          Episode.builder()
              .episodeNumber(1)
              .season(season)
              .files(Set.of(MediaFile.builder().filepathUri("file:///episode.mkv").build()))
              .build());

      var result = seriesService.findEpisodes(season.getId());

      assertThat(result).extracting(Episode::getEpisodeNumber).containsExactly(1, 2);
    }

    @Test
    @DisplayName("Should return each season and series once when episodes of one season are given")
    void shouldReturnEachSeasonAndSeriesOnceWhenEpisodesOfOneSeasonAreGiven() {
      var series = seriesRepository.save(Series.builder().title("Breaking Bad").build());
      var season = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var pilot = episodeRepository.save(Episode.builder().episodeNumber(1).season(season).build());
      var second =
          episodeRepository.save(Episode.builder().episodeNumber(2).season(season).build());
      var episodeIds = List.of(pilot.getId(), second.getId(), UUID.randomUUID());

      assertThat(seriesService.findEpisodesByIds(episodeIds))
          .containsExactlyInAnyOrder(pilot, second);
      assertThat(seriesService.findSeasonsByEpisodeIds(episodeIds)).containsExactly(season);
      assertThat(seriesService.findSeriesByEpisodeIds(episodeIds)).containsExactly(series);
    }

    @Test
    @DisplayName("Should return only the requested seasons when an id matches no season")
    void shouldReturnOnlyTheRequestedSeasonsWhenAnIdMatchesNoSeason() {
      var first = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var second = seasonRepository.save(Season.builder().seasonNumber(2).build());
      seasonRepository.save(Season.builder().seasonNumber(3).build());

      assertThat(
              seriesService.findSeasonsByIds(
                  List.of(first.getId(), second.getId(), UUID.randomUUID())))
          .containsExactlyInAnyOrder(first, second);
    }

    @Test
    @DisplayName("Should return only the requested series when an id matches no series")
    void shouldReturnOnlyTheRequestedSeriesWhenAnIdMatchesNoSeries() {
      var drama = seriesRepository.save(Series.builder().title("Drama").build());
      var comedy = seriesRepository.save(Series.builder().title("Comedy").build());
      seriesRepository.save(Series.builder().title("Western").build());

      assertThat(
              seriesService.findSeriesByIds(
                  List.of(drama.getId(), comedy.getId(), UUID.randomUUID())))
          .containsExactlyInAnyOrder(drama, comedy);
    }

    @Test
    @DisplayName("Should return no season and no series when the ids name no episode")
    void shouldReturnNoSeasonAndNoSeriesWhenIdsNameNoEpisode() {
      var movieId = List.of(UUID.randomUUID());

      assertThat(seriesService.findSeasonsByEpisodeIds(movieId)).isEmpty();
      assertThat(seriesService.findSeriesByEpisodeIds(movieId)).isEmpty();
    }
  }

  @Nested
  @DisplayName("Sorting")
  class Sorting {

    @Test
    @DisplayName("Should apply default title ASC sort when given empty filter")
    void shouldApplyDefaultTitleAscSortWhenGivenEmptyFilter() {
      seriesRepository.save(seriesBuilder("Zebra").build());
      seriesRepository.save(seriesBuilder("Apple").build());

      var result =
          seriesService.getSeriesWithFilter(
              everyItem(MediaFilter.builder().build()), firstRows(10));

      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Apple", "Zebra");
    }

    @Test
    @DisplayName("Should apply provided sort direction when given explicit filter")
    void shouldApplyProvidedSortDirectionWhenGivenExplicitFilter() {
      seriesRepository.save(seriesBuilder("Apple").build());
      seriesRepository.save(seriesBuilder("Zebra").build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.TITLE)
              .sortDirection(SortDirection.DESC)
              .build();

      var result = seriesService.getSeriesWithFilter(everyItem(filter), firstRows(10));

      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Zebra", "Apple");
    }
  }

  @Nested
  @DisplayName("Cursor Pagination")
  class CursorPagination {

    @Test
    @DisplayName("Should paginate forward using cursor when sorted by title")
    void shouldPaginateForwardUsingCursorWhenSortedByTitle() {
      seriesRepository.save(seriesBuilder("Apple").build());
      seriesRepository.save(seriesBuilder("Banana").build());
      seriesRepository.save(seriesBuilder("Cherry").build());

      var filter = MediaFilter.builder().build();
      var firstPage = seriesService.getSeriesWithFilter(everyItem(filter), firstRows(1));

      assertThat(firstPage.rows()).hasSize(1);
      assertThat(firstPage.rows().getFirst().item().getTitle()).isEqualTo("Apple");
      assertThat(firstPage.hasNextPage()).isTrue();

      var lastItem = firstPage.rows().getLast();
      var secondPage =
          seriesService.getSeriesWithFilter(
              everyItem(filter), rowsFrom(1, PaginationDirection.FORWARD, lastItem));

      assertThat(secondPage.rows()).hasSize(1);
      assertThat(secondPage.rows().getFirst().item().getTitle()).isEqualTo("Banana");
      assertThat(secondPage.hasNextPage()).isTrue();
    }

    @Test
    @DisplayName("Should paginate backward using cursor when sorted by title")
    void shouldPaginateBackwardUsingCursorWhenSortedByTitle() {
      seriesRepository.save(seriesBuilder("Apple").build());
      seriesRepository.save(seriesBuilder("Banana").build());
      seriesRepository.save(seriesBuilder("Cherry").build());

      var filter = MediaFilter.builder().build();
      var allSeries = seriesService.getSeriesWithFilter(everyItem(filter), firstRows(3));
      var lastItem = allSeries.rows().getLast();

      var backwardPage =
          seriesService.getSeriesWithFilter(
              everyItem(filter), rowsFrom(1, PaginationDirection.REVERSE, lastItem));

      assertThat(backwardPage.rows()).hasSize(1);
      assertThat(backwardPage.rows().getFirst().item().getTitle()).isEqualTo("Banana");
      assertThat(backwardPage.hasPreviousPage()).isTrue();
    }

    @Test
    @DisplayName("Should return empty connection when no series exist")
    void shouldReturnEmptyConnectionWhenNoSeriesExist() {
      var result =
          seriesService.getSeriesWithFilter(
              everyItem(MediaFilter.builder().build()), firstRows(10));

      assertThat(result.rows()).isEmpty();
      assertThat(result.hasNextPage()).isFalse();
      assertThat(result.hasPreviousPage()).isFalse();
    }
  }

  @Nested
  @DisplayName("Metadata Lifecycle")
  class MetadataLifecycle {

    @Test
    @DisplayName("Should fetch required artwork for saved series when creating series")
    void shouldFetchRequiredArtworkForSavedSeriesWhenCreatingSeries() {
      var series =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Breaking Bad")
              .build();
      var imageSources = List.<ImageSource>of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg"));
      var metadataResult = new MetadataResult<>(series, imageSources, Map.of(), Map.of());

      var saved = seriesService.createSeriesWithAssociations(metadataResult, artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().saved(1).unavailable(1).build());
      assertThat(imageTypesOf(saved.getId(), ImageEntityType.SERIES))
          .containsOnly(ImageType.POSTER);
    }

    @Test
    @DisplayName("Should report unavailable artwork when creating series without image sources")
    void shouldReportUnavailableArtworkWhenCreatingSeriesWithoutImageSources() {
      var series =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Breaking Bad")
              .build();
      var metadataResult = new MetadataResult<>(series, List.of(), Map.of(), Map.of());

      seriesService.createSeriesWithAssociations(metadataResult, artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().unavailable(2).build());
      assertThat(imageDownloader.getDownloadCount()).isZero();
    }

    @Test
    @DisplayName("Should fetch season artwork for saved season when season has image sources")
    void shouldFetchSeasonArtworkForSavedSeasonWhenSeasonHasImageSources() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of(new TmdbImageSource(ImageType.POSTER, "/season1.jpg")))
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .imageSources(List.of())
                          .build()))
              .build();

      var season = seriesService.createSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().saved(1).unavailable(1).build());
      assertThat(imageTypesOf(season.getId(), ImageEntityType.SEASON))
          .containsOnly(ImageType.POSTER);
    }

    @Test
    @DisplayName("Should fetch episode artwork for each saved episode when episodes have stills")
    void shouldFetchEpisodeArtworkForEachSavedEpisodeWhenEpisodesHaveStills() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of())
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .imageSources(
                              List.of(new TmdbImageSource(ImageType.STILL, "/ep1_still.jpg")))
                          .build(),
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(2)
                          .name("Cat's in the Bag...")
                          .imageSources(
                              List.of(new TmdbImageSource(ImageType.STILL, "/ep2_still.jpg")))
                          .build()))
              .build();

      var season = seriesService.createSeasonWithEpisodes(seasonRequest(series, details, library));

      awaitArtwork();
      var savedEpisodes = episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId());
      assertThat(savedEpisodes)
          .hasSize(2)
          .allSatisfy(episode ->
              assertThat(imageTypesOf(episode.getId(), ImageEntityType.EPISODE))
                  .containsOnly(ImageType.STILL));
    }

    @Test
    @DisplayName("Should report unavailable season and episode artwork when sources are empty")
    void shouldReportUnavailableSeasonAndEpisodeArtworkWhenSourcesAreEmpty() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of())
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .imageSources(List.of())
                          .build()))
              .build();

      seriesService.createSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().unavailable(2).build());
      assertThat(imageDownloader.getDownloadCount()).isZero();
    }

    @Test
    @DisplayName(
        "Should persist season and episodes with all metadata fields when details provided")
    void shouldPersistSeasonAndEpisodesWithAllMetadataFieldsWhenDetailsProvided() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .overview("The first season of Breaking Bad.")
              .airDate(LocalDate.of(2008, 1, 20))
              .imageSources(List.of())
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .overview("A chemistry teacher turns to crime.")
                          .airDate(LocalDate.of(2008, 1, 20))
                          .runtime(58)
                          .imageSources(List.of())
                          .build(),
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(2)
                          .name("Cat's in the Bag...")
                          .overview("Walt and Jesse deal with the aftermath.")
                          .airDate(LocalDate.of(2008, 1, 27))
                          .runtime(48)
                          .imageSources(List.of())
                          .build()))
              .build();

      var season = seriesService.createSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), 1)).isPresent();
      assertThat(season.getTitle()).isEqualTo("Season 1");
      assertThat(season.getSeasonNumber()).isEqualTo(1);
      assertThat(season.getOverview()).isEqualTo("The first season of Breaking Bad.");
      assertThat(season.getAirDate()).isEqualTo(LocalDate.of(2008, 1, 20));
      assertThat(season.getSeries().getId()).isEqualTo(series.getId());

      var episodes = episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId());
      assertThat(episodes).hasSize(2);
      assertThat(episodes).extracting(Episode::getEpisodeNumber).containsExactlyInAnyOrder(1, 2);
      assertThat(episodes)
          .extracting(Episode::getTitle)
          .containsExactlyInAnyOrder("Pilot", "Cat's in the Bag...");
      assertThat(episodes)
          .extracting(Episode::getOverview)
          .containsExactlyInAnyOrder(
              "A chemistry teacher turns to crime.", "Walt and Jesse deal with the aftermath.");
      assertThat(episodes).extracting(Episode::getRuntime).containsExactlyInAnyOrder(58, 48);
    }

    @Test
    @DisplayName("Should save season with no episodes when episode list is empty")
    void shouldSaveSeasonWithNoEpisodesWhenEpisodeListIsEmpty() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var details =
          SeasonDetails.builder()
              .name("Specials")
              .seasonNumber(0)
              .imageSources(List.of(new TmdbImageSource(ImageType.POSTER, "/specials.jpg")))
              .episodes(List.of())
              .build();

      var season = seriesService.createSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(season.getTitle()).isEqualTo("Specials");
      assertThat(season.getSeasonNumber()).isZero();
      assertThat(episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId())).isEmpty();

      assertThat(awaitArtwork().counts()).isEqualTo(FinishedImageCounts.builder().saved(1).build());
      assertThat(imageTypesOf(season.getId(), ImageEntityType.SEASON))
          .containsOnly(ImageType.POSTER);
    }

    @Test
    @DisplayName("Should report unavailable stills only for episodes without image sources")
    void shouldReportUnavailableStillsOnlyForEpisodesWithoutImageSources() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of())
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .imageSources(
                              List.of(new TmdbImageSource(ImageType.STILL, "/ep1_still.jpg")))
                          .build(),
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(2)
                          .name("Cat's in the Bag...")
                          .imageSources(List.of())
                          .build(),
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(3)
                          .name("...And the Bag's in the River")
                          .imageSources(
                              List.of(new TmdbImageSource(ImageType.STILL, "/ep3_still.jpg")))
                          .build()))
              .build();

      var season = seriesService.createSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().saved(2).unavailable(2).build());
      var savedEpisodes = episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId());
      assertThat(savedEpisodes)
          .extracting(
              Episode::getEpisodeNumber,
              episode -> imageTypesOf(episode.getId(), ImageEntityType.EPISODE).isEmpty())
          .containsExactlyInAnyOrder(tuple(1, false), tuple(2, true), tuple(3, false));
    }

    @Test
    @DisplayName("Should overwrite scalar fields when refreshing series metadata")
    void shouldOverwriteScalarFieldsWhenRefreshingSeriesMetadata() {
      var existing =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Old Title")
                  .originalTitle("Old Original")
                  .titleSort("old title")
                  .tagline("Old tagline")
                  .summary("Old summary")
                  .runtime(30)
                  .contentRating(new ContentRating("MPAA", "PG", "US"))
                  .firstAirDate(LocalDate.of(2000, 1, 1))
                  .build());

      var fresh =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("New Title")
              .originalTitle("New Original")
              .titleSort("new title")
              .tagline("New tagline")
              .summary("New summary")
              .runtime(60)
              .contentRating(new ContentRating("TV Parental Guidelines", "TV-MA", "US"))
              .firstAirDate(LocalDate.of(2020, 6, 15))
              .build();
      var metadataResult = new MetadataResult<>(fresh, List.of(), Map.of(), Map.of());

      var result = seriesService.refreshSeriesMetadata(existing, metadataResult, artworkRun);

      assertThat(result.getTitle()).isEqualTo("New Title");
      assertThat(result.getOriginalTitle()).isEqualTo("New Original");
      assertThat(result.getTitleSort()).isEqualTo("new title");
      assertThat(result.getTagline()).isEqualTo("New tagline");
      assertThat(result.getSummary()).isEqualTo("New summary");
      assertThat(result.getRuntime()).isEqualTo(60);
      assertThat(result.getContentRating().value()).isEqualTo("TV-MA");
      assertThat(result.getFirstAirDate()).isEqualTo(LocalDate.of(2020, 6, 15));
      assertThat(result.getId()).isEqualTo(existing.getId());

      var persisted = seriesRepository.findById(result.getId()).orElseThrow();
      assertThat(persisted.getTitle()).isEqualTo("New Title");
    }

    @Test
    @DisplayName("Should overwrite existing fields with null when fresh metadata has null fields")
    void shouldOverwriteExistingFieldsWithNullWhenFreshMetadataHasNullFields() {
      var existing =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .tagline("Old tagline")
                  .summary("Old summary")
                  .contentRating(new ContentRating("MPAA", "PG", "US"))
                  .build());

      var fresh =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Breaking Bad")
              .titleSort("breaking bad")
              .build();
      var metadataResult = new MetadataResult<>(fresh, List.of(), Map.of(), Map.of());

      var result = seriesService.refreshSeriesMetadata(existing, metadataResult, artworkRun);

      assertThat(result.getTagline()).isNull();
      assertThat(result.getSummary()).isNull();
      assertThat(result.getContentRating()).isNull();
    }

    @Test
    @DisplayName("Should update associations when refreshing series metadata")
    void shouldUpdateAssociationsWhenRefreshingSeriesMetadata() {
      var existing =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());

      var fresh =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Breaking Bad")
              .cast(List.of(Person.builder().name("Bryan Cranston").sourceId("17419").build()))
              .directors(List.of(Person.builder().name("Vince Gilligan").sourceId("66633").build()))
              .genres(Set.of(Genre.builder().name("Drama").sourceId("18").build()))
              .studios(Set.of(Company.builder().name("Sony Pictures").sourceId("11073").build()))
              .build();
      var metadataResult = MetadataFixture.<Series>metadataResultBuilder().entity(fresh).build();

      var result = seriesService.refreshSeriesMetadata(existing, metadataResult, artworkRun);

      assertThat(result.getCast()).extracting(Person::getName).containsExactly("Bryan Cranston");
      assertThat(result.getDirectors())
          .extracting(Person::getName)
          .containsExactly("Vince Gilligan");
      assertThat(result.getGenres()).extracting(Genre::getName).containsExactly("Drama");
      assertThat(result.getStudios()).extracting(Company::getName).containsExactly("Sony Pictures");
    }

    @Test
    @DisplayName("Should fetch required artwork for existing series when refreshing metadata")
    void shouldFetchRequiredArtworkForExistingSeriesWhenRefreshingMetadata() {
      var existing =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var imageSources = List.<ImageSource>of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg"));
      var fresh =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Breaking Bad")
              .build();
      var metadataResult = new MetadataResult<>(fresh, imageSources, Map.of(), Map.of());

      seriesService.refreshSeriesMetadata(existing, metadataResult, artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().saved(1).unavailable(1).build());
      assertThat(imageTypesOf(existing.getId(), ImageEntityType.SERIES))
          .containsOnly(ImageType.POSTER);
    }

    @Test
    @DisplayName("Should report unavailable artwork when refreshing series with empty sources")
    void shouldReportUnavailableArtworkWhenRefreshingSeriesWithEmptySources() {
      var existing =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var fresh =
          Series.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Breaking Bad")
              .build();
      var metadataResult = new MetadataResult<>(fresh, List.of(), Map.of(), Map.of());

      seriesService.refreshSeriesMetadata(existing, metadataResult, artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().unavailable(2).build());
    }

    @Test
    @DisplayName("Should update existing season when refreshing with matching season number")
    void shouldUpdateExistingSeasonWhenRefreshingWithMatchingSeasonNumber() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();

      var existingSeason =
          seasonRepository.saveAndFlush(
              Season.builder()
                  .title("Old Season 1")
                  .seasonNumber(1)
                  .overview("Old overview")
                  .series(series)
                  .library(library)
                  .build());

      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .overview("Updated overview")
              .airDate(LocalDate.of(2008, 1, 20))
              .imageSources(List.of())
              .episodes(List.of())
              .build();

      var result = seriesService.refreshSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(result.getId()).isEqualTo(existingSeason.getId());
      assertThat(result.getTitle()).isEqualTo("Season 1");
      assertThat(result.getOverview()).isEqualTo("Updated overview");
      assertThat(result.getAirDate()).isEqualTo(LocalDate.of(2008, 1, 20));
      assertThat(seasonRepository.findBySeriesIdOrderBySeasonNumber(series.getId())).hasSize(1);
    }

    @Test
    @DisplayName("Should create new season when refreshing with unknown season number")
    void shouldCreateNewSeasonWhenRefreshingWithUnknownSeasonNumber() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();

      var details =
          SeasonDetails.builder()
              .name("Season 2")
              .seasonNumber(2)
              .overview("The second season")
              .imageSources(List.of())
              .episodes(List.of())
              .build();

      var result = seriesService.refreshSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(result.getTitle()).isEqualTo("Season 2");
      assertThat(result.getSeasonNumber()).isEqualTo(2);
      assertThat(result.getSeries().getId()).isEqualTo(series.getId());
    }

    @Test
    @DisplayName("Should update existing episode when refreshing with matching episode number")
    void shouldUpdateExistingEpisodeWhenRefreshingWithMatchingEpisodeNumber() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var season =
          seasonRepository.saveAndFlush(
              Season.builder()
                  .title("Season 1")
                  .seasonNumber(1)
                  .series(series)
                  .library(library)
                  .build());
      var existingEpisode =
          episodeRepository.save(
              Episode.builder()
                  .title("Old Pilot")
                  .episodeNumber(1)
                  .overview("Old overview")
                  .season(season)
                  .library(library)
                  .build());

      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of())
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .overview("Updated pilot overview")
                          .airDate(LocalDate.of(2008, 1, 20))
                          .runtime(58)
                          .imageSources(List.of())
                          .build()))
              .build();

      seriesService.refreshSeasonWithEpisodes(seasonRequest(series, details, library));

      var episodes = episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId());
      assertThat(episodes).hasSize(1);
      assertThat(episodes.getFirst().getId()).isEqualTo(existingEpisode.getId());
      assertThat(episodes.getFirst().getTitle()).isEqualTo("Pilot");
      assertThat(episodes.getFirst().getOverview()).isEqualTo("Updated pilot overview");
      assertThat(episodes.getFirst().getRuntime()).isEqualTo(58);
    }

    @Test
    @DisplayName("Should create new episode when refreshing with unknown episode number")
    void shouldCreateNewEpisodeWhenRefreshingWithUnknownEpisodeNumber() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();
      var season =
          seasonRepository.saveAndFlush(
              Season.builder()
                  .title("Season 1")
                  .seasonNumber(1)
                  .series(series)
                  .library(library)
                  .build());
      episodeRepository.save(
          Episode.builder()
              .title("Pilot")
              .episodeNumber(1)
              .season(season)
              .library(library)
              .build());

      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of())
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .imageSources(List.of())
                          .build(),
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(2)
                          .name("Cat's in the Bag...")
                          .imageSources(List.of())
                          .build()))
              .build();

      seriesService.refreshSeasonWithEpisodes(seasonRequest(series, details, library));

      var episodes = episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId());
      assertThat(episodes).hasSize(2);
      assertThat(episodes)
          .extracting(Episode::getTitle)
          .containsExactlyInAnyOrder("Pilot", "Cat's in the Bag...");
    }

    @Test
    @DisplayName("Should fetch season and episode artwork when refreshing season")
    void shouldFetchSeasonAndEpisodeArtworkWhenRefreshingSeason() {
      var series =
          seriesRepository.save(
              Series.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Breaking Bad")
                  .build());
      var library = Library.builder().id(UUID.randomUUID()).name("TV Shows").build();

      var details =
          SeasonDetails.builder()
              .name("Season 1")
              .seasonNumber(1)
              .imageSources(List.of(new TmdbImageSource(ImageType.POSTER, "/season1.jpg")))
              .episodes(
                  List.of(
                      SeasonDetails.EpisodeDetails.builder()
                          .episodeNumber(1)
                          .name("Pilot")
                          .imageSources(
                              List.of(new TmdbImageSource(ImageType.STILL, "/ep1_still.jpg")))
                          .build()))
              .build();

      var season = seriesService.refreshSeasonWithEpisodes(seasonRequest(series, details, library));

      assertThat(awaitArtwork().counts()).isEqualTo(FinishedImageCounts.builder().saved(2).build());
      assertThat(imageTypesOf(season.getId(), ImageEntityType.SEASON))
          .containsOnly(ImageType.POSTER);
      assertThat(episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId()))
          .singleElement()
          .satisfies(episode ->
              assertThat(imageTypesOf(episode.getId(), ImageEntityType.EPISODE))
                  .containsOnly(ImageType.STILL));
    }
  }

  private SeasonWithEpisodesRequest seasonRequest(
      Series series, SeasonDetails details, Library library) {
    series.setLibrary(library);
    return SeasonWithEpisodesRequest.builder()
        .series(series)
        .details(details)
        .library(library)
        .artworkRun(artworkRun)
        .build();
  }

  private ArtworkRunSummary awaitArtwork() {
    return artwork.closeAndAwait(artworkRun);
  }

  private List<ImageType> imageTypesOf(UUID entityId, ImageEntityType entityType) {
    return imageRepository.findByEntityIdAndEntityType(entityId, entityType).stream()
        .map(Image::getImageType)
        .distinct()
        .toList();
  }

  private static Series.SeriesBuilder<?, ?> seriesBuilder(String title) {
    return Series.builder().title(title).titleSort(title);
  }
}
