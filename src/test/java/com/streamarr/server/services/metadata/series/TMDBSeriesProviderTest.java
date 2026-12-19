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
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.tmdb.TmdbApiException;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
  @DisplayName("Should fetch season details again when the cached failure is a minute old")
  void shouldFetchSeasonDetailsAgainWhenTheCachedFailureIsAMinuteOld() {
    var libraryId = UUID.randomUUID();
    failSeasonFiveOnceWithoutAScanEnding(libraryId);

    clock.advance(Duration.ofMinutes(1));
    var result = provider.getSeasonDetails(libraryId, "1396", 5);

    assertThat(found(result).name()).isEqualTo("Season 5");
  }

  @Test
  @DisplayName(
      "Should repeat the cached failure without calling TMDB when the failure is under a minute"
          + " old")
  void shouldRepeatTheCachedFailureWithoutCallingTmdbWhenTheFailureIsUnderAMinuteOld() {
    var libraryId = UUID.randomUUID();
    failSeasonFiveOnceWithoutAScanEnding(libraryId);

    clock.advance(Duration.ofSeconds(59));
    var result = provider.getSeasonDetails(libraryId, "1396", 5);

    assertThat(result)
        .as("TMDB answers again, so only the cached failure can fail this lookup")
        .isInstanceOfSatisfying(
            MetadataFetchOutcome.Failed.class,
            failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
  }

  @Test
  @DisplayName("Should find a newly aired season when the cached season list is an hour old")
  void shouldFindANewlyAiredSeasonWhenTheCachedSeasonListIsAnHourOld() {
    var libraryId = UUID.randomUUID();
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1));
    provider.getAvailableSeasonNumbers(libraryId, "1396");
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1, 2));
    fakeTmdbHttpService.setTvSeasonDetails(
        "1396", 2, TmdbTvSeason.builder().name("Season 2").seasonNumber(2).build());

    clock.advance(Duration.ofHours(1));
    var result = provider.getSeasonDetails(libraryId, "1396", 2);

    assertThat(found(result).name()).isEqualTo("Season 2");
  }

  @Test
  @DisplayName(
      "Should answer from the cached season list without calling TMDB when the list is under an"
          + " hour old")
  void shouldAnswerFromTheCachedSeasonListWithoutCallingTmdbWhenTheListIsUnderAnHourOld() {
    var libraryId = UUID.randomUUID();
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1));
    provider.getAvailableSeasonNumbers(libraryId, "1396");
    fakeTmdbHttpService.setTvSeriesMetadata("1396", seriesWithSeasons(1, 2));

    clock.advance(Duration.ofMinutes(59));
    var result = provider.getAvailableSeasonNumbers(libraryId, "1396");

    assertThat(found(result))
        .as("TMDB lists season 2 now, so only the cached list can leave it out")
        .containsExactly(1);
  }

  private void failSeasonFiveOnceWithoutAScanEnding(UUID libraryId) {
    fakeTmdbHttpService.setTvSeriesMetadata("1396", TmdbTvSeries.builder().build());
    fakeTmdbHttpService.setTvSeasonDetails(
        "1396", 5, TmdbTvSeason.builder().name("Season 5").seasonNumber(5).build());
    fakeTmdbHttpService.setTvSeasonDetailsFailure("1396", 5, new IOException("Connection reset"));
    assertThat(provider.getSeasonDetails(libraryId, "1396", 5))
        .as("TMDB fails the first lookup of season 5")
        .isInstanceOf(MetadataFetchOutcome.Failed.class);
    fakeTmdbHttpService.clearTvSeasonDetailsFailure("1396", 5);
  }

  private static TmdbTvSeries seriesWithSeasons(int... seasonNumbers) {
    return TmdbTvSeries.builder()
        .seasons(
            Arrays.stream(seasonNumbers)
                .mapToObj(number -> TmdbTvSeasonSummary.builder().seasonNumber(number).build())
                .toList())
        .build();
  }
}
