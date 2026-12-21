package com.streamarr.server.services.metadata.series;

import static com.streamarr.server.fixtures.MetadataFixture.found;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.events.library.RefreshEndedEvent;
import com.streamarr.server.services.events.library.ScanEndedEvent;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.tmdb.TmdbAlternativeTitle;
import com.streamarr.server.services.metadata.tmdb.TmdbApiException;
import com.streamarr.server.services.metadata.tmdb.TmdbTvAlternativeTitles;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSearchResult;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSearchResults;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeason;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeasonSummary;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeries;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("TMDB Series Provider Tests")
class TMDBSeriesProviderTest {

  private FakeTmdbHttpService fakeTmdbHttpService;
  private MutableClock clock;
  private TMDBSeriesProvider provider;

  @BeforeEach
  void setUp() {
    fakeTmdbHttpService = new FakeTmdbHttpService();
    clock = new MutableClock();
    var searchDelegate = new TmdbSearchDelegate(fakeTmdbHttpService);
    provider = new TMDBSeriesProvider(fakeTmdbHttpService, searchDelegate, clock);
  }

  @Test
  @DisplayName("Should resolve season number when series metadata available")
  void shouldResolveSeasonNumberWhenSeriesMetadataAvailable() {
    var series =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).airDate("2020-01-15").build()))
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", series);

    var result = provider.resolveSeasonNumber(UUID.randomUUID(), "1396", 2020);

    assertThat(result).isEqualTo(new MetadataFetchOutcome.Found<>(1));
  }

  @Test
  @DisplayName("Should report a failed season lookup and fetch again when the season list fails")
  void shouldReportAFailedSeasonLookupAndFetchAgainWhenTheSeasonListFails() {
    var libraryId = UUID.randomUUID();
    fakeTmdbHttpService.setTvSeriesMetadataFailure(
        "1396", new TmdbApiException(401, "Invalid API key"));

    var failed = provider.resolveSeasonNumber(libraryId, "1396", 2020);
    fakeTmdbHttpService.clearTvSeriesMetadataFailure("1396");
    fakeTmdbHttpService.setTvSeriesMetadata(
        "1396",
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).airDate("2020-01-15").build()))
            .build());
    var retried = provider.resolveSeasonNumber(libraryId, "1396", 2020);

    assertThat(failed)
        .isInstanceOfSatisfying(
            MetadataFetchOutcome.Failed.class,
            failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.MISCONFIGURED));
    assertThat(retried).isEqualTo(new MetadataFetchOutcome.Found<>(1));
  }

  @Test
  @DisplayName("Should report a failed season list when the series cannot be fetched")
  void shouldReportAFailedSeasonListWhenTheSeriesCannotBeFetched() {
    fakeTmdbHttpService.setTvSeriesMetadataFailure("1396", new IOException("Connection reset"));

    var result = provider.getAvailableSeasonNumbers(UUID.randomUUID(), "1396");

    assertThat(result).isInstanceOf(MetadataFetchOutcome.Failed.class);
  }

  @Test
  @DisplayName("Should return fresh data when cache cleared by scan ended")
  void shouldReturnFreshDataWhenCacheClearedByScanEnded() {
    var initialSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).airDate("2020-01-15").build()))
            .build();

    var libraryId = UUID.randomUUID();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", initialSeries);
    provider.resolveSeasonNumber(libraryId, "1396", 2020);

    var updatedSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(3).airDate("2020-03-01").build()))
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", updatedSeries);
    provider.onScanEnded(new ScanEndedEvent(libraryId));

    var result = provider.resolveSeasonNumber(libraryId, "1396", 2020);
    assertThat(result).isEqualTo(new MetadataFetchOutcome.Found<>(3));
  }

  @Test
  @DisplayName("Should return fresh data when cache cleared by refresh ended")
  void shouldReturnFreshDataWhenCacheClearedByRefreshEnded() {
    var initialSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).airDate("2020-01-15").build()))
            .build();

    var libraryId = UUID.randomUUID();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", initialSeries);
    provider.resolveSeasonNumber(libraryId, "1396", 2020);

    var updatedSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(3).airDate("2020-03-01").build()))
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", updatedSeries);
    provider.onRefreshEnded(new RefreshEndedEvent(libraryId));

    var result = provider.resolveSeasonNumber(libraryId, "1396", 2020);
    assertThat(result).isEqualTo(new MetadataFetchOutcome.Found<>(3));
  }

  @Test
  @DisplayName("Should return fresh season numbers when cache cleared by refresh ended")
  void shouldReturnFreshSeasonNumbersWhenCacheClearedByRefreshEnded() {
    var initialSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).build(),
                    TmdbTvSeasonSummary.builder().seasonNumber(2).build()))
            .build();

    var libraryId = UUID.randomUUID();
    fakeTmdbHttpService.setTvSeriesMetadata("1396", initialSeries);
    provider.getAvailableSeasonNumbers(libraryId, "1396");

    var updatedSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).build(),
                    TmdbTvSeasonSummary.builder().seasonNumber(2).build(),
                    TmdbTvSeasonSummary.builder().seasonNumber(3).build()))
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", updatedSeries);
    provider.onRefreshEnded(new RefreshEndedEvent(libraryId));

    var result = provider.getAvailableSeasonNumbers(libraryId, "1396");
    assertThat(found(result)).containsExactly(1, 2, 3);
  }

  @Test
  @DisplayName("Should not clear other library cache when refresh ended for specific library")
  void shouldNotClearOtherLibraryCacheWhenRefreshEndedForSpecificLibrary() {
    var libraryA = UUID.randomUUID();
    var libraryB = UUID.randomUUID();

    var initialSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).airDate("2020-01-15").build()))
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", initialSeries);

    provider.resolveSeasonNumber(libraryA, "1396", 2020);
    provider.resolveSeasonNumber(libraryB, "1396", 2020);

    var updatedSeries =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(5).airDate("2020-05-01").build()))
            .build();
    fakeTmdbHttpService.setTvSeriesMetadata("1396", updatedSeries);
    provider.onRefreshEnded(new RefreshEndedEvent(libraryA));

    assertThat(provider.resolveSeasonNumber(libraryA, "1396", 2020))
        .isEqualTo(new MetadataFetchOutcome.Found<>(5));

    assertThat(provider.resolveSeasonNumber(libraryB, "1396", 2020))
        .isEqualTo(new MetadataFetchOutcome.Found<>(1));
  }

  @Test
  @DisplayName("Should return empty from cache when season details previously failed")
  void shouldReturnEmptyFromCacheWhenSeasonDetailsPreviouslyFailed() {
    var validSeason =
        TmdbTvSeason.builder()
            .name("Season 5")
            .seasonNumber(5)
            .episodes(Collections.emptyList())
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", TmdbTvSeries.builder().build());
    fakeTmdbHttpService.setSeasonDetailsFailOnFirstCall("1396", 5);
    fakeTmdbHttpService.setTvSeasonDetails("1396", 5, validSeason);

    var libraryId = UUID.randomUUID();

    var firstResult = provider.getSeasonDetails(libraryId, "1396", 5);
    assertThat(firstResult).isInstanceOf(MetadataFetchOutcome.NotFound.class);

    var secondResult = provider.getSeasonDetails(libraryId, "1396", 5);
    assertThat(secondResult)
        .as("Second call should repeat the cached failure despite TMDB now having data")
        .isInstanceOf(MetadataFetchOutcome.NotFound.class);
  }

  @Test
  @DisplayName("Should report season not found when season not in summaries")
  void shouldReportSeasonNotFoundWhenSeasonNotInSummaries() {
    var series =
        TmdbTvSeries.builder()
            .seasons(
                List.of(
                    TmdbTvSeasonSummary.builder().seasonNumber(1).build(),
                    TmdbTvSeasonSummary.builder().seasonNumber(2).build(),
                    TmdbTvSeasonSummary.builder().seasonNumber(3).build()))
            .build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", series);

    var result = provider.getSeasonDetails(UUID.randomUUID(), "1396", 99);

    assertThat(result).isInstanceOf(MetadataFetchOutcome.NotFound.class);
  }

  @Test
  @DisplayName("Should still call API when summaries are empty")
  void shouldStillCallApiWhenSummariesAreEmpty() {
    var series = TmdbTvSeries.builder().build();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", series);

    var validSeason =
        TmdbTvSeason.builder()
            .name("Season 5")
            .seasonNumber(5)
            .episodes(Collections.emptyList())
            .build();

    fakeTmdbHttpService.setTvSeasonDetails("1396", 5, validSeason);

    var result = provider.getSeasonDetails(UUID.randomUUID(), "1396", 5);
    assertThat(found(result).name()).isEqualTo("Season 5");
  }

  @Test
  @DisplayName("Should find series when year-filtered search returns no results")
  void shouldFindSeriesWhenYearFilteredSearchReturnsNoResults() {
    var videoInfo = VideoFileParserResult.builder().title("Patriot").year("2017").build();

    var patriotResult =
        TmdbTvSearchResult.builder()
            .id(56484)
            .name("Patriot")
            .originalName("Patriot")
            .firstAirDate("2015-11-05")
            .popularity(25.0)
            .build();

    fakeTmdbHttpService.setTvSearchResponse(
        "2017", TmdbTvSearchResults.builder().results(Collections.emptyList()).build());
    fakeTmdbHttpService.setTvSearchResponse(
        null, TmdbTvSearchResults.builder().results(List.of(patriotResult)).build());

    var result = provider.search(videoInfo);

    assertThat(result)
        .isInstanceOfSatisfying(
            Found.class,
            found -> {
              assertThat(found.result().externalId()).isEqualTo("56484");
              assertThat(found.result().externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
            });
  }

  @Test
  @DisplayName("Should clear negative season details cache when scan ends")
  void shouldClearNegativeSeasonDetailsCacheWhenScanEnds() {
    var validSeason =
        TmdbTvSeason.builder()
            .name("Season 5")
            .seasonNumber(5)
            .episodes(Collections.emptyList())
            .build();

    var libraryId = UUID.randomUUID();

    fakeTmdbHttpService.setTvSeriesMetadata("1396", TmdbTvSeries.builder().build());
    fakeTmdbHttpService.setSeasonDetailsFailOnFirstCall("1396", 5);
    fakeTmdbHttpService.setTvSeasonDetails("1396", 5, validSeason);

    var firstResult = provider.getSeasonDetails(libraryId, "1396", 5);
    assertThat(firstResult).isInstanceOf(MetadataFetchOutcome.NotFound.class);

    provider.onScanEnded(new ScanEndedEvent(libraryId));

    var afterClearResult = provider.getSeasonDetails(libraryId, "1396", 5);
    assertThat(afterClearResult)
        .as("After cache clear, should fetch fresh data from TMDB")
        .isInstanceOf(MetadataFetchOutcome.Found.class);
  }

  @Test
  @DisplayName(
      "Should answer from the failure until one minute after it when the season is looked up"
          + " again")
  void shouldAnswerFromTheFailureUntilOneMinuteAfterItWhenTheSeasonIsLookedUpAgain() {
    var libraryId = UUID.randomUUID();
    fakeTmdbHttpService.setTvSeriesMetadata("1396", TmdbTvSeries.builder().build());
    fakeTmdbHttpService.setTvSeasonDetails(
        "1396", 5, TmdbTvSeason.builder().name("Season 5").seasonNumber(5).build());
    fakeTmdbHttpService.setTvSeasonDetailsFailure("1396", 5, new IOException("Connection reset"));
    provider.getSeasonDetails(libraryId, "1396", 5);
    fakeTmdbHttpService.clearTvSeasonDetailsFailure("1396", 5);
    fakeTmdbHttpService.answerOnlyTheNextRequest();

    clock.advance(Duration.ofSeconds(59));
    var reused = provider.getSeasonDetails(libraryId, "1396", 5);
    clock.advance(Duration.ofSeconds(1));
    var retried = provider.getSeasonDetails(libraryId, "1396", 5);

    assertThat(reused)
        .as("59 seconds after the failure, the cached failure answers")
        .isInstanceOfSatisfying(
            MetadataFetchOutcome.Failed.class,
            failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
    assertThat(found(retried).name())
        .as("TMDB answers one more request, so the lookup at 59 seconds must not have used it")
        .isEqualTo("Season 5");
  }

  @Test
  @DisplayName(
      "Should answer from the season list until one hour after its fetch when the series is"
          + " looked up again")
  void shouldAnswerFromTheSeasonListUntilOneHourAfterItsFetchWhenTheSeriesIsLookedUpAgain() {
    var libraryId = UUID.randomUUID();
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1));
    provider.getAvailableSeasonNumbers(libraryId, "1396");
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1, 2));
    fakeTmdbHttpService.answerOnlyTheNextRequest();

    clock.advance(Duration.ofMinutes(59));
    var reused = provider.getAvailableSeasonNumbers(libraryId, "1396");
    clock.advance(Duration.ofMinutes(1));
    var refreshed = provider.getAvailableSeasonNumbers(libraryId, "1396");
    var reusedAfterRefresh = provider.getAvailableSeasonNumbers(libraryId, "1396");

    assertThat(found(reused))
        .as("59 minutes after the fetch, the cached list answers")
        .containsExactly(1);
    assertThat(found(refreshed))
        .as("one hour after the fetch, TMDB's newer list answers")
        .containsExactly(1, 2);
    assertThat(found(reusedAfterRefresh))
        .as("TMDB answers no more requests, so the newer list must be cached")
        .containsExactly(1, 2);
  }

  @Test
  @DisplayName(
      "Should keep the newer season list when a slower lookup of the same series finishes later")
  void shouldKeepTheNewerSeasonListWhenASlowerLookupOfTheSameSeriesFinishesLater()
      throws Exception {
    var libraryId = UUID.randomUUID();
    var slowAnswerChosen = new CountDownLatch(1);
    var releaseSlowAnswer = new CountDownLatch(1);
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1));
    fakeTmdbHttpService.beforeNextTvSeriesMetadataReturns(() -> {
      slowAnswerChosen.countDown();
      awaitWithinBound(releaseSlowAnswer);
    });

    MetadataFetchOutcome<List<Integer>> fasterAnswer;
    MetadataFetchOutcome<List<Integer>> slowerAnswer;
    try (var lookups = Executors.newVirtualThreadPerTaskExecutor()) {
      var slowLookup = lookups.submit(() -> provider.getAvailableSeasonNumbers(libraryId, "1396"));
      try {
        awaitWithinBound(slowAnswerChosen);
        fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1, 2));
        fakeTmdbHttpService.answerOnlyTheNextRequest();
        fasterAnswer =
            lookups
                .submit(() -> provider.getAvailableSeasonNumbers(libraryId, "1396"))
                .get(5, TimeUnit.SECONDS);
      } finally {
        releaseSlowAnswer.countDown();
      }

      slowerAnswer = slowLookup.get(5, TimeUnit.SECONDS);
    }

    var laterAnswer = provider.getAvailableSeasonNumbers(libraryId, "1396");

    assertThat(found(fasterAnswer))
        .as("the faster lookup returns TMDB's newer list")
        .containsExactly(1, 2);
    assertThat(found(slowerAnswer))
        .as("the slower lookup returns the newer list it kept, not its own older answer")
        .containsExactly(1, 2);
    assertThat(found(laterAnswer))
        .as("the slower lookup's older list must not replace the newer list, which is still fresh")
        .containsExactly(1, 2);
  }

  private static TmdbTvSeries seriesWithSeasons(int... seasonNumbers) {
    return TmdbTvSeries.builder()
        .seasons(
            Arrays.stream(seasonNumbers)
                .mapToObj(number -> TmdbTvSeasonSummary.builder().seasonNumber(number).build())
                .toList())
        .build();
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for a lookup", interrupted);
    }
  }

  @Nested
  @DisplayName("Alternative title matching")
  class AlternativeTitleMatchingTests {

    private static final String FOLDER_TITLE = "The Silent Harbor";
    private static final String FOLDER_YEAR = "2019";

    private final VideoFileParserResult folder =
        VideoFileParserResult.builder().title(FOLDER_TITLE).year(FOLDER_YEAR).build();

    @Test
    @DisplayName(
        "Should match a series by alternative title when its name and original name differ from the folder")
    void shouldMatchASeriesByAlternativeTitleWhenItsNameAndOriginalNameDifferFromTheFolder() {
      var renamed =
          TmdbTvSearchResult.builder()
              .id(601)
              .name("Moonlit Crossing")
              .originalName("静かな港")
              .firstAirDate("2019-04-07")
              .build();
      fakeTmdbHttpService.setTvSearchResponse(FOLDER_YEAR, tvSearchResults(renamed));
      fakeTmdbHttpService.setTvAlternativeTitles(
          "601", tvAlternativeTitles("Le Port silencieux", FOLDER_TITLE));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("601"));
    }

    @Test
    @DisplayName("Should match a series when only case, accents, spacing and punctuation differ")
    void shouldMatchASeriesWhenOnlyCaseAccentsSpacingAndPunctuationDiffer() {
      var video = VideoFileParserResult.builder().title("Λύρα  紺").year(FOLDER_YEAR).build();
      var series =
          TmdbTvSearchResult.builder()
              .id(618)
              .name("Cinder Tapestry")
              .firstAirDate("2019-07-23")
              .build();
      fakeTmdbHttpService.setTvSearchResponse(FOLDER_YEAR, tvSearchResults(series));
      fakeTmdbHttpService.setTvAlternativeTitles("618", tvAlternativeTitles("ΛΥΡΑ-紺!"));

      assertThat(provider.search(video))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("618"));
    }

    @ParameterizedTest
    @CsvSource({"621, 622", "622, 621"})
    @DisplayName("Should report no match when two same-year series share an alternative title")
    void shouldReportNoMatchWhenTwoSameYearSeriesShareAnAlternativeTitle(
        int firstId, int secondId) {
      var series = TmdbTvSearchResult.builder().name("Clay Spindle").firstAirDate("2019-03-11");
      fakeTmdbHttpService.setTvSearchResponse(
          FOLDER_YEAR, tvSearchResults(series.id(firstId).build(), series.id(secondId).build()));
      fakeTmdbHttpService.setTvAlternativeTitles("621", tvAlternativeTitles(FOLDER_TITLE));
      fakeTmdbHttpService.setTvAlternativeTitles("622", tvAlternativeTitles("THE SILENT-HÁRBOR"));

      assertThat(provider.search(folder)).isInstanceOf(NotFound.class);
    }

    @Test
    @DisplayName(
        "Should not request alternative titles when a series name matches the folder title")
    void shouldNotRequestAlternativeTitlesWhenASeriesNameMatchesTheFolderTitle() {
      var matching =
          TmdbTvSearchResult.builder()
              .id(601)
              .name(FOLDER_TITLE)
              .firstAirDate("2019-04-07")
              .build();
      fakeTmdbHttpService.setTvSearchResponse(FOLDER_YEAR, tvSearchResults(matching));

      var outcome = provider.search(folder);

      assertThat(outcome).isInstanceOf(Found.class);
      assertThat(fakeTmdbHttpService.getTvAlternativeTitlesRequests()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should not request alternative titles when a series original name matches the folder title")
    void shouldNotRequestAlternativeTitlesWhenASeriesOriginalNameMatchesTheFolderTitle() {
      var localized =
          TmdbTvSearchResult.builder()
              .id(601)
              .name("Moonlit Crossing")
              .originalName(FOLDER_TITLE)
              .firstAirDate("2019-04-07")
              .build();
      fakeTmdbHttpService.setTvSearchResponse(FOLDER_YEAR, tvSearchResults(localized));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("601"));
      assertThat(fakeTmdbHttpService.getTvAlternativeTitlesRequests()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should neither request nor match alternative titles when the series first aired in another year")
    void shouldNeitherRequestNorMatchAlternativeTitlesWhenTheSeriesFirstAiredInAnotherYear() {
      var previousYear =
          TmdbTvSearchResult.builder()
              .id(602)
              .name("Moonlit Crossing")
              .firstAirDate("2018-10-14")
              .build();
      fakeTmdbHttpService.setTvSearchResponse(FOLDER_YEAR, tvSearchResults(previousYear));
      fakeTmdbHttpService.setTvAlternativeTitles("602", tvAlternativeTitles(FOLDER_TITLE));

      var outcome = provider.search(folder);

      assertThat(outcome).isInstanceOf(NotFound.class);
      assertThat(fakeTmdbHttpService.getTvAlternativeTitlesRequests()).isEmpty();
    }

    @Test
    @DisplayName("Should report a retryable failure when the alternative titles request fails")
    void shouldReportARetryableFailureWhenTheAlternativeTitlesRequestFails() {
      var renamed =
          TmdbTvSearchResult.builder()
              .id(601)
              .name("Moonlit Crossing")
              .firstAirDate("2019-04-07")
              .build();
      var timeout = new IOException("TMDB alternative titles request timed out");
      fakeTmdbHttpService.setTvSearchResponse(FOLDER_YEAR, tvSearchResults(renamed));
      fakeTmdbHttpService.setTvAlternativeTitlesFailure("601", timeout);

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              TemporarilyUnavailable.class,
              unavailable -> {
                assertThat(unavailable.cause()).isSameAs(timeout);
                assertThat(unavailable.reason()).isEqualTo(ItemFailureReason.TEMPORARY);
              });
    }
  }

  private static TmdbTvSearchResults tvSearchResults(TmdbTvSearchResult... results) {
    return TmdbTvSearchResults.builder().results(List.of(results)).build();
  }

  private static TmdbTvAlternativeTitles tvAlternativeTitles(String... titles) {
    return TmdbTvAlternativeTitles.builder()
        .results(
            Arrays.stream(titles)
                .map(title -> TmdbAlternativeTitle.builder().title(title).build())
                .toList())
        .build();
  }
}
