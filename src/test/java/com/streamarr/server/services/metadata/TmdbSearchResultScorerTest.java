package com.streamarr.server.services.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.metadata.TmdbSearchResultScorer.CandidateResult;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("TMDB Search Result Scorer Tests")
class TmdbSearchResultScorerTest {

  @Nested
  @DisplayName("Title similarity scoring")
  class TitleSimilarityTests {

    @Test
    @DisplayName("Should score highest when title matches exactly")
    void shouldScoreHighestWhenTitleMatchesExactly() {
      var candidates = List.of(new CandidateResult("Breaking Bad", "Breaking Bad", "2008"));

      var result = TmdbSearchResultScorer.selectBestMatch("Breaking Bad", "2008", candidates);

      assertThat(result).isPresent();
      assertThat(result.getAsInt()).isZero();
    }

    @Test
    @DisplayName("Should score above threshold when title matches fuzzily")
    void shouldScoreAboveThresholdWhenTitleMatchesFuzzily() {
      var candidates = List.of(new CandidateResult("WALL-E", "WALL·E", "2008"));

      var result = TmdbSearchResultScorer.selectBestMatch("WALL-E", "2008", candidates);

      assertThat(result).isPresent();
    }

    @Test
    @DisplayName("Should normalize titles when comparing candidates")
    void shouldNormalizeTitlesWhenComparingCandidates() {
      var candidates = List.of(new CandidateResult("The Office", "The Office", "2005"));

      var result = TmdbSearchResultScorer.selectBestMatch("office", null, candidates);

      assertThat(result).isPresent();
      assertThat(result.getAsInt()).isZero();
    }

    @Test
    @DisplayName("Should treat Unicode equivalents as identical when normalizing titles")
    void shouldTreatUnicodeEquivalentsAsIdenticalWhenNormalizingTitles() {
      var candidates = List.of(new CandidateResult("8½", "Otto e mezzo", "1963"));

      var result = TmdbSearchResultScorer.selectBestMatch("8 1/2", "1963", candidates);

      assertThat(result).isPresent();
      assertThat(result.getAsInt()).isZero();
    }

    @Test
    @DisplayName("Should return empty when title is empty after normalization")
    void shouldReturnEmptyWhenTitleIsEmptyAfterNormalization() {
      var candidates = List.of(new CandidateResult("!!!...", "!!!...", "2020"));

      var result = TmdbSearchResultScorer.selectBestMatch("!!!...", "2020", candidates);

      assertThat(result).isEmpty();
    }
  }

  @Nested
  @DisplayName("Release year and TMDB result order")
  class YearAndOrderTests {

    @ParameterizedTest
    @CsvSource({
      "Lantern, Lantern on the Pier, 2019-01-01",
      "Seabird, Seabird Summer, 2019-02-01",
      "The Harbor Example, Harbor Example Day, 2017-12-01",
      "The Night Ferry, Night Ferry Home, 2019-03-01",
      "Harbor Example, Harbor Example 2, 2017-12-01"
    })
    @DisplayName("Should prefer the exact title when its release year is one year off")
    void shouldPreferTheExactTitleWhenItsReleaseYearIsOneYearOff(
        String title, String partialTitle, String releaseDate) {
      var candidates =
          List.of(
              new CandidateResult(partialTitle, null, "2018-06-01"),
              new CandidateResult(title, null, releaseDate));

      assertThat(TmdbSearchResultScorer.selectBestMatch(title, "2018", candidates)).hasValue(1);
    }

    @Test
    @DisplayName("Should prefer the adjacent year when neither identical title matches the year")
    void shouldPreferTheAdjacentYearWhenNeitherIdenticalTitleMatchesTheYear() {
      var candidates =
          List.of(
              new CandidateResult("Lantern", null, "2008"),
              new CandidateResult("Lantern", null, "2017"));

      assertThat(TmdbSearchResultScorer.selectBestMatch("Lantern", "2018", candidates)).hasValue(1);
    }

    @Test
    @DisplayName("Should prefer result when year matches parsed year")
    void shouldPreferResultWhenYearMatchesParsedYear() {
      var candidates =
          List.of(
              new CandidateResult("The Office", "The Office", "2001"),
              new CandidateResult("The Office", "The Office", "2005"));

      var result = TmdbSearchResultScorer.selectBestMatch("The Office", "2005", candidates);

      assertThat(result).isPresent();
      assertThat(result.getAsInt()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"2010, 2010", ", 2020", "unknown, 2020", "20, 2020", "'', 2020"})
    @DisplayName("Should keep TMDB order when identical titles tie on year")
    void shouldKeepTmdbOrderWhenIdenticalTitlesTieOnYear(String parsedYear, String secondYear) {
      var candidates =
          List.of(
              new CandidateResult("Inception", "Inception", "2010"),
              new CandidateResult("Inception", "Inception", secondYear));

      var result = TmdbSearchResultScorer.selectBestMatch("Inception", parsedYear, candidates);

      assertThat(result).hasValue(0);
    }
  }

  @Nested
  @DisplayName("Result selection")
  class ResultSelectionTests {

    @Test
    @DisplayName("Should reject all results when scores are below minimum threshold")
    void shouldRejectAllResultsWhenScoresAreBelowMinimumThreshold() {
      var candidates = List.of(new CandidateResult("Interpol Code 8", "Interpol Code 8", "2020"));

      var result = TmdbSearchResultScorer.selectBestMatch("8½", "1963", candidates);

      assertThat(result).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleCandidateMatchCases")
    @DisplayName("Should select best match when single candidate provided")
    void shouldSelectBestMatchWhenSingleCandidateProvided(
        String scenario, String query, String queryYear, CandidateResult candidate) {
      var result = TmdbSearchResultScorer.selectBestMatch(query, queryYear, List.of(candidate));

      assertThat(result).isPresent();
      assertThat(result.getAsInt()).isZero();
    }

    static Stream<Arguments> singleCandidateMatchCases() {
      return Stream.of(
          Arguments.of(
              "original name scores higher than primary",
              "Breaking Bad",
              "2008",
              new CandidateResult("Localized Title", "Breaking Bad", "2008")),
          Arguments.of(
              "null query year",
              "Breaking Bad",
              null,
              new CandidateResult("Breaking Bad", "Breaking Bad", "2008")),
          Arguments.of(
              "null candidate year",
              "Breaking Bad",
              "2008",
              new CandidateResult("Breaking Bad", "Breaking Bad", null)));
    }

    @Test
    @DisplayName("Should reject a dissimilar title when the year matches")
    void shouldRejectADissimilarTitleWhenTheYearMatches() {
      var candidates = List.of(new CandidateResult("Walls Have Ears", "Walls Have Ears", "2008"));

      var result = TmdbSearchResultScorer.selectBestMatch("WALL-E", "2008", candidates);

      assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should select correct match when multiple results provided")
    void shouldSelectCorrectMatchWhenMultipleResultsProvided() {
      var candidates =
          List.of(
              new CandidateResult("Interpol Code 8", "Interpol Code 8", "2020"),
              new CandidateResult("8½", "Otto e mezzo", "1963"));

      var result = TmdbSearchResultScorer.selectBestMatch("8½", "1963", candidates);

      assertThat(result).isPresent();
      assertThat(result.getAsInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should return empty when candidate list is empty")
    void shouldReturnEmptyWhenCandidateListIsEmpty() {
      var result = TmdbSearchResultScorer.selectBestMatch("Breaking Bad", "2008", List.of());

      assertThat(result).isEmpty();
    }
  }
}
