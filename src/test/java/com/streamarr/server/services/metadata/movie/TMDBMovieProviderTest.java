package com.streamarr.server.services.metadata.movie;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResult;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResults;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
}
