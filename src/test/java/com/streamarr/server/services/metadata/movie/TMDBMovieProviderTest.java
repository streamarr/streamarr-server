package com.streamarr.server.services.metadata.movie;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.tmdb.TmdbAlternativeTitle;
import com.streamarr.server.services.metadata.tmdb.TmdbAlternativeTitles;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResult;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResults;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("TMDB Movie Provider Tests")
class TMDBMovieProviderTest {

  private final FakeTmdbHttpService fakeTmdbHttpService = new FakeTmdbHttpService();

  private final TmdbSearchDelegate searchDelegate = new TmdbSearchDelegate(fakeTmdbHttpService);

  private final TMDBMovieProvider provider =
      new TMDBMovieProvider(fakeTmdbHttpService, searchDelegate);

  @ParameterizedTest
  @CsvSource({", 101", "2018, 101", "2019, 102"})
  @DisplayName("Should use the year then TMDB order when same-title movies lack popularity data")
  void shouldUseTheYearThenTmdbOrderWhenSameTitleMoviesLackPopularityData(
      String year, String expectedId) {
    var video = VideoFileParserResult.builder().title("Seabird").year(year).build();
    var first =
        TmdbSearchResult.builder().id(101).title("Seabird").releaseDate("2018-12-01").build();
    var second =
        TmdbSearchResult.builder()
            .id(102)
            .title("Seabird")
            .releaseDate("2019-01-01")
            .popularity(900.0)
            .build();
    fakeTmdbHttpService.setMovieSearchResponse(
        year, TmdbSearchResults.builder().results(List.of(first, second)).build());

    assertThat(provider.search(video))
        .isInstanceOfSatisfying(
            Found.class, found -> assertThat(found.result().externalId()).isEqualTo(expectedId));
  }

  @Test
  @DisplayName("Should find movie when year-filtered search returns no results")
  void shouldFindMovieWhenYearFilteredSearchReturnsNoResults() {
    var videoInfo = VideoFileParserResult.builder().title("Arrival").year("2015").build();

    var arrivalResult =
        TmdbSearchResult.builder()
            .id(329865)
            .title("Arrival")
            .originalTitle("Arrival")
            .releaseDate("2016-11-11")
            .popularity(45.0)
            .build();

    fakeTmdbHttpService.setMovieSearchResponse(
        "2015", TmdbSearchResults.builder().results(Collections.emptyList()).build());
    fakeTmdbHttpService.setMovieSearchResponse(
        null, TmdbSearchResults.builder().results(List.of(arrivalResult)).build());

    var result = provider.search(videoInfo);

    assertThat(result)
        .isInstanceOfSatisfying(
            Found.class,
            found -> {
              assertThat(found.result().externalId()).isEqualTo("329865");
              assertThat(found.result().externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
            });
  }

  @Test
  @DisplayName(
      "Should return unavailable and keep interrupt status when the movie search is interrupted")
  void shouldReturnUnavailableAndKeepInterruptStatusWhenTheMovieSearchIsInterrupted() {
    var interruption = new InterruptedException("TMDB movie search interrupted");
    fakeTmdbHttpService.setMovieSearchInterruption(interruption);

    try {
      var outcome =
          provider.search(VideoFileParserResult.builder().title("Arrival").year("2016").build());

      assertThat(outcome)
          .isInstanceOfSatisfying(
              TemporarilyUnavailable.class,
              unavailable -> assertThat(unavailable.cause()).isSameAs(interruption));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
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
        "Should match a movie by alternative title when its title and original title differ from the folder")
    void shouldMatchAMovieByAlternativeTitleWhenItsTitleAndOriginalTitleDifferFromTheFolder() {
      var rereleased =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .originalTitle("静かな港")
              .releaseDate("2019-05-10")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(rereleased));
      fakeTmdbHttpService.setMovieAlternativeTitles(
          "501", alternativeTitles("Le Port silencieux", FOLDER_TITLE));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("501"));
    }

    @Test
    @DisplayName(
        "Should match the same-year movie whose alternative title matches when several movies share the year")
    void shouldMatchTheSameYearMovieWhoseAlternativeTitleMatchesWhenSeveralMoviesShareTheYear() {
      var unrelated =
          TmdbSearchResult.builder().id(503).title("Night Ferry").releaseDate("2019-02-01").build();
      var rereleased =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(unrelated, rereleased));
      fakeTmdbHttpService.setMovieAlternativeTitles("503", alternativeTitles("Midnight Boat"));
      fakeTmdbHttpService.setMovieAlternativeTitles("501", alternativeTitles(FOLDER_TITLE));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("501"));
    }

    @Test
    @DisplayName(
        "Should match the movie with the closest alternative title when several titles pass the threshold")
    void shouldMatchTheMovieWithTheClosestAlternativeTitleWhenSeveralTitlesPassTheThreshold() {
      var nearFirst =
          TmdbSearchResult.builder().id(503).title("Night Ferry").releaseDate("2019-02-01").build();
      var closestMiddle =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      var nearLast =
          TmdbSearchResult.builder()
              .id(504)
              .title("Quiet Waters")
              .releaseDate("2019-09-30")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(
          FOLDER_YEAR, searchResults(nearFirst, closestMiddle, nearLast));
      fakeTmdbHttpService.setMovieAlternativeTitles(
          "503", alternativeTitles("Silent Harbor Lights"));
      fakeTmdbHttpService.setMovieAlternativeTitles(
          "501", alternativeTitles("Midnight Boat", "Silent Harbour", "Ferry at Dawn"));
      fakeTmdbHttpService.setMovieAlternativeTitles(
          "504", alternativeTitles("The Silent Harbor Story"));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("501"));
    }

    @Test
    @DisplayName(
        "Should request and match only the same-year movie when the results span several years")
    void shouldRequestAndMatchOnlyTheSameYearMovieWhenTheResultsSpanSeveralYears() {
      var previousYear =
          TmdbSearchResult.builder()
              .id(502)
              .title("Moonlit Crossing")
              .releaseDate("2018-11-02")
              .build();
      var sameYear =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      var nextYear =
          TmdbSearchResult.builder()
              .id(504)
              .title("Moonlit Crossing")
              .releaseDate("2020-03-15")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(
          FOLDER_YEAR, searchResults(previousYear, sameYear, nextYear));
      fakeTmdbHttpService.setMovieAlternativeTitles("502", alternativeTitles(FOLDER_TITLE));
      fakeTmdbHttpService.setMovieAlternativeTitles("501", alternativeTitles(FOLDER_TITLE));
      fakeTmdbHttpService.setMovieAlternativeTitles("504", alternativeTitles(FOLDER_TITLE));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("501"));
      assertThat(fakeTmdbHttpService.getMovieAlternativeTitlesRequests()).containsExactly("501");
    }

    @Test
    @DisplayName(
        "Should not request alternative titles when a movie's title matches the folder title")
    void shouldNotRequestAlternativeTitlesWhenAMoviesTitleMatchesTheFolderTitle() {
      var sameYearMiss =
          TmdbSearchResult.builder().id(503).title("Night Ferry").releaseDate("2019-02-01").build();
      var matching =
          TmdbSearchResult.builder().id(501).title(FOLDER_TITLE).releaseDate("2019-05-10").build();
      fakeTmdbHttpService.setMovieSearchResponse(
          FOLDER_YEAR, searchResults(sameYearMiss, matching));
      fakeTmdbHttpService.setMovieAlternativeTitles("503", alternativeTitles(FOLDER_TITLE));

      var outcome = provider.search(folder);

      assertThat(outcome)
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("501"));
      assertThat(fakeTmdbHttpService.getMovieAlternativeTitlesRequests()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should not request alternative titles when a movie's original title matches the folder title")
    void shouldNotRequestAlternativeTitlesWhenAMoviesOriginalTitleMatchesTheFolderTitle() {
      var localized =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .originalTitle(FOLDER_TITLE)
              .releaseDate("2019-05-10")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(localized));

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              Found.class, found -> assertThat(found.result().externalId()).isEqualTo("501"));
      assertThat(fakeTmdbHttpService.getMovieAlternativeTitlesRequests()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should neither request nor match alternative titles when the movie was released in another year")
    void shouldNeitherRequestNorMatchAlternativeTitlesWhenTheMovieWasReleasedInAnotherYear() {
      var previousYear =
          TmdbSearchResult.builder()
              .id(502)
              .title("Moonlit Crossing")
              .releaseDate("2018-11-02")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(previousYear));
      fakeTmdbHttpService.setMovieAlternativeTitles("502", alternativeTitles(FOLDER_TITLE));

      var outcome = provider.search(folder);

      assertThat(outcome).isInstanceOf(NotFound.class);
      assertThat(fakeTmdbHttpService.getMovieAlternativeTitlesRequests()).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "2019-05-10")
    @DisplayName("Should not request alternative titles when the folder name has no year")
    void shouldNotRequestAlternativeTitlesWhenTheFolderNameHasNoYear(String releaseDate) {
      var rereleased =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate(releaseDate)
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(null, searchResults(rereleased));
      fakeTmdbHttpService.setMovieAlternativeTitles("501", alternativeTitles(FOLDER_TITLE));

      var outcome = provider.search(VideoFileParserResult.builder().title(FOLDER_TITLE).build());

      assertThat(outcome).isInstanceOf(NotFound.class);
      assertThat(fakeTmdbHttpService.getMovieAlternativeTitlesRequests()).isEmpty();
    }

    @Test
    @DisplayName("Should report no match when no alternative title resembles the folder title")
    void shouldReportNoMatchWhenNoAlternativeTitleResemblesTheFolderTitle() {
      var unrelated =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(unrelated));
      fakeTmdbHttpService.setMovieAlternativeTitles("501", alternativeTitles("Midnight Boat"));

      assertThat(provider.search(folder)).isInstanceOf(NotFound.class);
    }

    @ParameterizedTest
    @MethodSource("unnamedAlternativeTitles")
    @DisplayName("Should report no match when TMDB returns no named alternative titles")
    void shouldReportNoMatchWhenTmdbReturnsNoNamedAlternativeTitles(TmdbAlternativeTitles titles) {
      var rereleased =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(rereleased));
      fakeTmdbHttpService.setMovieAlternativeTitles("501", titles);

      assertThat(provider.search(folder)).isInstanceOf(NotFound.class);
    }

    static Stream<TmdbAlternativeTitles> unnamedAlternativeTitles() {
      return Stream.of(
          TmdbAlternativeTitles.builder().build(),
          TmdbAlternativeTitles.builder()
              .titles(List.of(TmdbAlternativeTitle.builder().iso31661("US").build()))
              .build());
    }

    @Test
    @DisplayName("Should report a retryable failure when the alternative titles request fails")
    void shouldReportARetryableFailureWhenTheAlternativeTitlesRequestFails() {
      var rereleased =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      var timeout = new IOException("TMDB alternative titles request timed out");
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(rereleased));
      fakeTmdbHttpService.setMovieAlternativeTitlesFailure("501", timeout);

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              TemporarilyUnavailable.class,
              unavailable -> {
                assertThat(unavailable.cause()).isSameAs(timeout);
                assertThat(unavailable.reason()).isEqualTo(ItemFailureReason.TEMPORARY);
              });
    }

    @Test
    @DisplayName(
        "Should report a retryable failure when a later lookup fails after an earlier movie matched")
    void shouldReportARetryableFailureWhenALaterLookupFailsAfterAnEarlierMovieMatched() {
      var matching =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      var failing =
          TmdbSearchResult.builder().id(503).title("Night Ferry").releaseDate("2019-02-01").build();
      var timeout = new IOException("TMDB alternative titles request timed out");
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(matching, failing));
      fakeTmdbHttpService.setMovieAlternativeTitles("501", alternativeTitles(FOLDER_TITLE));
      fakeTmdbHttpService.setMovieAlternativeTitlesFailure("503", timeout);

      assertThat(provider.search(folder))
          .isInstanceOfSatisfying(
              TemporarilyUnavailable.class,
              unavailable -> assertThat(unavailable.cause()).isSameAs(timeout));
    }

    @Test
    @DisplayName(
        "Should return unavailable and keep interrupt status when the lookup is interrupted")
    void shouldReturnUnavailableAndKeepInterruptStatusWhenTheLookupIsInterrupted() {
      var rereleased =
          TmdbSearchResult.builder()
              .id(501)
              .title("Moonlit Crossing")
              .releaseDate("2019-05-10")
              .build();
      var interruption = new InterruptedException("TMDB alternative titles lookup interrupted");
      fakeTmdbHttpService.setMovieSearchResponse(FOLDER_YEAR, searchResults(rereleased));
      fakeTmdbHttpService.setMovieAlternativeTitlesInterruption("501", interruption);

      try {
        var outcome = provider.search(folder);

        assertThat(outcome)
            .isInstanceOfSatisfying(
                TemporarilyUnavailable.class,
                unavailable -> assertThat(unavailable.cause()).isSameAs(interruption));
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
    }
  }

  private static TmdbSearchResults searchResults(TmdbSearchResult... results) {
    return TmdbSearchResults.builder().results(List.of(results)).build();
  }

  private static TmdbAlternativeTitles alternativeTitles(String... titles) {
    return TmdbAlternativeTitles.builder()
        .titles(
            Arrays.stream(titles)
                .map(title -> TmdbAlternativeTitle.builder().title(title).build())
                .toList())
        .build();
  }
}
