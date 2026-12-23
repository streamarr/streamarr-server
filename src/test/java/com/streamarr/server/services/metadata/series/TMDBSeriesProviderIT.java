package com.streamarr.server.services.metadata.series;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.streamarr.server.fixtures.MetadataFixture.found;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.services.events.library.ScanEndedEvent;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.metadata.MetadataSearchOutcome;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.RemoteSearchResult;
import com.streamarr.server.services.metadata.TheMovieDatabaseHttpService;
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.tmdb.TmdbApiException;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.InvalidNullException;

@Tag("IntegrationTest")
@DisplayName("TMDB Series Provider Integration Tests")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TMDBSeriesProviderIT {

  private final WireMockServer wireMock = new WireMockServer(wireMockConfig().dynamicPort());

  private TMDBSeriesProvider provider;
  private Library savedLibrary;

  @BeforeAll
  void setupLibrary() {
    wireMock.start();
    var client = HttpClient.newHttpClient();
    var httpService =
        new TheMovieDatabaseHttpService(
            "test-api-token",
            wireMock.baseUrl(),
            wireMock.baseUrl(),
            client,
            client,
            new ObjectMapper(),
            Clock.systemUTC());
    provider =
        new TMDBSeriesProvider(httpService, new TmdbSearchDelegate(httpService), Clock.systemUTC());
    savedLibrary =
        LibraryFixtureCreator.buildFakeSeriesLibrary().toBuilder().id(UUID.randomUUID()).build();
  }

  @AfterAll
  void stopWireMock() {
    wireMock.stop();
  }

  @BeforeEach
  void resetStubs() {
    wireMock.resetAll();
    provider.onScanEnded(new ScanEndedEvent(savedLibrary.getId()));
  }

  // --- search() tests ---

  @Test
  @DisplayName("Should return remote search result when TMDB returns TV results")
  void shouldReturnRemoteSearchResultWhenTmdbReturnsTvResults() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo("Breaking Bad"))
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
                              "id": 1396,
                              "name": "Breaking Bad",
                              "original_name": "Breaking Bad",
                              "first_air_date": "2008-01-20",
                              "overview": "A chemistry teacher diagnosed with cancer.",
                              "popularity": 150.0,
                              "vote_count": 12000,
                              "vote_average": 8.9
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var result = provider.search(VideoFileParserResult.builder().title("Breaking Bad").build());

    var found = requireFound(result);
    assertThat(found.title()).isEqualTo("Breaking Bad");
    assertThat(found.externalId()).isEqualTo("1396");
    assertThat(found.externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
  }

  @Test
  @DisplayName(
      "Should match a series by an alternative title when TMDB lists it under another name")
  void shouldMatchASeriesByAnAlternativeTitleWhenTmdbListsItUnderAnotherName() {
    stubSearchListingRenamedSeries();
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/601/alternative_titles"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 601,
                          "results": [
                            { "iso_3166_1": "FR", "title": "Le Port silencieux", "type": "" },
                            { "iso_3166_1": "US", "title": "The Silent Harbor", "type": "" }
                          ]
                        }
                        """)));

    var result =
        provider.search(
            VideoFileParserResult.builder().title("The Silent Harbor").year("2019").build());

    var found = requireFound(result);
    assertThat(found.externalId()).isEqualTo("601");
    assertThat(found.title()).isEqualTo("Moonlit Crossing");
  }

  @Test
  @DisplayName("Should report a retryable failure when TMDB lists a null alternative title")
  void shouldReportARetryableFailureWhenTmdbListsANullAlternativeTitle() {
    stubSearchListingRenamedSeries();
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/601/alternative_titles"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        { "id": 601, "results": [null] }
                        """)));

    var result =
        provider.search(
            VideoFileParserResult.builder().title("The Silent Harbor").year("2019").build());

    assertThat(result)
        .isInstanceOfSatisfying(
            TemporarilyUnavailable.class,
            unavailable -> {
              assertThat(unavailable.cause())
                  .isInstanceOf(IOException.class)
                  .hasCauseInstanceOf(InvalidNullException.class);
              assertThat(unavailable.reason()).isEqualTo(ItemFailureReason.TEMPORARY);
            });
  }

  private void stubSearchListingRenamedSeries() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo("The Silent Harbor"))
            .withQueryParam("first_air_date_year", equalTo("2019"))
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
                              "id": 601,
                              "name": "Moonlit Crossing",
                              "original_name": "静かな港",
                              "first_air_date": "2019-04-07"
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));
  }

  @Test
  @DisplayName("Should return not found when TMDB returns no TV results")
  void shouldReturnNotFoundWhenTmdbReturnsTvNoResults() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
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

    var result = provider.search(VideoFileParserResult.builder().title("Nonexistent Show").build());

    assertThat(result).isInstanceOf(NotFound.class);
  }

  @Test
  @DisplayName("Should return unavailable when TMDB TV search API returns error")
  void shouldReturnUnavailableWhenTmdbTvSearchApiReturnsError() {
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

    var result = provider.search(VideoFileParserResult.builder().title("Test").build());

    assertThat(result)
        .isInstanceOfSatisfying(
            TemporarilyUnavailable.class,
            unavailable ->
                assertThat(unavailable.cause())
                    .isInstanceOfSatisfying(
                        TmdbApiException.class,
                        failure -> {
                          assertThat(failure.getStatusCode()).isEqualTo(500);
                          assertThat(failure).hasMessageContaining("Internal error.");
                        }));
  }

  @Test
  @DisplayName("Should find series by IMDB external ID when external ID provided")
  void shouldFindSeriesByImdbExternalIdWhenExternalIdProvided() {
    wireMock.stubFor(
        get(urlPathEqualTo("/find/tt0903747"))
            .withQueryParam("external_source", equalTo("imdb_id"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "tv_results": [
                            {
                              "id": 1396,
                              "name": "Breaking Bad",
                              "original_name": "Breaking Bad",
                              "first_air_date": "2008-01-20",
                              "overview": "A chemistry teacher diagnosed with cancer.",
                              "popularity": 150.0,
                              "vote_count": 12000,
                              "vote_average": 8.9
                            }
                          ]
                        }
                        """)));

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Breaking Bad")
                .externalId("tt0903747")
                .externalSource(ExternalSourceType.IMDB)
                .build());

    var found = requireFound(result);
    assertThat(found.title()).isEqualTo("Breaking Bad");
    assertThat(found.externalId()).isEqualTo("1396");
    assertThat(found.externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
  }

  @Test
  @DisplayName("Should fall back to text search when find by external ID returns no TV results")
  void shouldFallBackToTextSearchWhenFindByExternalIdReturnsNoTvResults() {
    wireMock.stubFor(
        get(urlPathEqualTo("/find/tt9999999"))
            .withQueryParam("external_source", equalTo("imdb_id"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "tv_results": []
                        }
                        """)));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo("Some Show"))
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
                              "id": 5555,
                              "name": "Some Show",
                              "original_name": "Some Show",
                              "first_air_date": "2020-01-01",
                              "popularity": 50.0,
                              "vote_count": 500,
                              "vote_average": 7.0
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Some Show")
                .externalId("tt9999999")
                .externalSource(ExternalSourceType.IMDB)
                .build());

    var found = requireFound(result);
    assertThat(found.title()).isEqualTo("Some Show");
    assertThat(found.externalId()).isEqualTo("5555");
  }

  @Test
  @DisplayName("Should return direct result when TMDB external ID provided")
  void shouldReturnDirectResultWhenTmdbExternalIdProvided() {
    stubMinimalSeriesResponse("1396");

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Breaking Bad")
                .externalId("1396")
                .externalSource(ExternalSourceType.TMDB)
                .build());

    var found = requireFound(result);
    assertThat(found.externalId()).isEqualTo("1396");
    assertThat(found.title()).isEqualTo("Breaking Bad");
    assertThat(found.externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
  }

  @Test
  @DisplayName("Should fall back to text search when external source is not in TMDB source map")
  void shouldFallBackToTextSearchWhenExternalSourceIsNotInTmdbSourceMap() {
    stubTextSearchResult("Test Show", 77777);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Test Show")
                .externalId("12345")
                .externalSource(ExternalSourceType.OMDB)
                .build());

    assertThat(requireFound(result).title()).isEqualTo("Test Show");
  }

  @Test
  @DisplayName("Should fall back to text search when find endpoint returns server error")
  void shouldFallBackToTextSearchWhenFindEndpointReturnsServerError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/find/tt1234567")).willReturn(aResponse().withStatus(500)));

    stubTextSearchResult("Fallback Show", 99999);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Fallback Show")
                .externalId("tt1234567")
                .externalSource(ExternalSourceType.IMDB)
                .build());

    assertThat(requireFound(result).title()).isEqualTo("Fallback Show");
  }

  @Test
  @DisplayName("Should fall back to text search when direct TMDB lookup returns server error")
  void shouldFallBackToTextSearchWhenDirectTmdbLookupReturnsServerError() {
    wireMock.stubFor(get(urlPathEqualTo("/tv/99999")).willReturn(aResponse().withStatus(500)));

    stubTextSearchResult("Fallback Show", 88888);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Fallback Show")
                .externalId("99999")
                .externalSource(ExternalSourceType.TMDB)
                .build());

    assertThat(requireFound(result).title()).isEqualTo("Fallback Show");
  }

  // --- getMetadata() tests ---

  @Test
  @DisplayName("Should map basic fields when TMDB returns TV series response")
  void shouldMapBasicFieldsWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getTitle()).isEqualTo("Breaking Bad");
    assertThat(series.getTagline()).isEqualTo("All Hail the King.");
    assertThat(series.getSummary())
        .isEqualTo("A chemistry teacher diagnosed with inoperable lung cancer.");
    assertThat(series.getFirstAirDate()).isEqualTo(LocalDate.of(2008, 1, 20));
    assertThat(series.getRuntime()).isEqualTo(47);
  }

  @Test
  @DisplayName("Should map content rating when TMDB returns TV series response")
  void shouldMapContentRatingWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getContentRating()).isNotNull();
    assertThat(series.getContentRating().system()).isEqualTo("TV Parental Guidelines");
    assertThat(series.getContentRating().value()).isEqualTo("TV-MA");
    assertThat(series.getContentRating().country()).isEqualTo("US");
  }

  @Test
  @DisplayName("Should map TMDB and IMDB external IDs when TMDB returns TV series response")
  void shouldMapExternalIdsWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getExternalIds()).hasSize(2);
    assertThat(series.getExternalIds())
        .extracting("externalSourceType")
        .containsExactlyInAnyOrder(ExternalSourceType.TMDB, ExternalSourceType.IMDB);
  }

  @Test
  @DisplayName("Should map cast in order when TMDB returns TV series response")
  void shouldMapCastInOrderWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getCast()).hasSize(2);
    assertThat(series.getCast().get(0).getName()).isEqualTo("Bryan Cranston");
    assertThat(series.getCast().get(0).getSourceId()).isEqualTo("17419");
    assertThat(series.getCast().get(1).getName()).isEqualTo("Aaron Paul");
  }

  @Test
  @DisplayName("Should map studios when TMDB returns TV series response")
  void shouldMapStudiosWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getStudios()).hasSize(1);
    assertThat(series.getStudios().iterator().next().getName())
        .isEqualTo("High Bridge Entertainment");
    assertThat(series.getStudios().iterator().next().getSourceId()).isEqualTo("2605");
  }

  @Test
  @DisplayName("Should map genres when TMDB returns TV series response")
  void shouldMapGenresWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getGenres()).hasSize(2);
    assertThat(series.getGenres()).extracting("name").containsExactlyInAnyOrder("Drama", "Crime");
  }

  @Test
  @DisplayName("Should map directors when TMDB returns TV series response")
  void shouldMapDirectorsWhenTmdbReturnsTvSeriesResponse() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getDirectors()).hasSize(1);
    assertThat(series.getDirectors().get(0).getName()).isEqualTo("Vince Gilligan");
    assertThat(series.getDirectors().get(0).getSourceId()).isEqualTo("66633");
  }

  @Test
  @DisplayName("Should normalize only the sort title when TMDB returns an accented series name")
  void shouldNormalizeOnlyTheSortTitleWhenTmdbReturnsAnAccentedSeriesName() {
    stubMinimalSeriesResponse(
        "1396",
        """
        ,"name": "~Ōkura Nights"
        """);

    var series = found(provider.getMetadata(buildSearchResult("1396"), savedLibrary)).entity();

    assertThat(series.getTitle()).isEqualTo("~Ōkura Nights");
    assertThat(series.getTitleSort()).isEqualTo("Okura Nights");
  }

  @Test
  @DisplayName("Should handle null credits when credits absent from TV response")
  void shouldHandleNullCreditsWhenCreditsAbsentFromTvResponse() {
    stubMinimalSeriesResponse("1396");

    var result = provider.getMetadata(buildSearchResult("1396"), savedLibrary);
    assertThat(found(result).entity().getCast()).isEmpty();
    assertThat(found(result).entity().getDirectors()).isEmpty();
  }

  @Test
  @DisplayName("Should report failed fetch when TMDB TV metadata API returns error")
  void shouldReportFailedFetchWhenTmdbTvMetadataApiReturnsError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396"))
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

    var result = provider.getMetadata(buildSearchResult("1396"), savedLibrary);

    assertThat(result).isInstanceOf(MetadataFetchOutcome.Failed.class);
  }

  @Test
  @DisplayName(
      "Should map original title and compute title sort when TV response includes original name")
  void shouldMapOriginalTitleAndComputeTitleSortWhenResponseIncludesOriginalName() {
    var series = getMetadataFromFullResponse();

    assertThat(series.getOriginalTitle()).isEqualTo("Breaking Bad");
    assertThat(series.getTitleSort()).isEqualTo("Breaking Bad");
  }

  @Test
  @DisplayName("Should build image sources when TV response includes backdrop and poster paths")
  void shouldBuildImageSourcesWhenResponseIncludesBackdropAndPosterPaths() {
    var result = getFullMetadataResult();

    assertThat(result.imageSources()).hasSize(2);
    assertThat(result.imageSources())
        .anyMatch(s ->
            s instanceof TmdbImageSource t
                && t.imageType() == ImageType.POSTER
                && "/ggFHVNu6YYI5L9pCfOacjizRGt.jpg".equals(t.pathFragment()))
        .anyMatch(s ->
            s instanceof TmdbImageSource t
                && t.imageType() == ImageType.BACKDROP
                && "/zzWGRQUhBaS2eSBzNkwpT2hKZVh.jpg".equals(t.pathFragment()));
  }

  @Test
  @DisplayName("Should skip content rating when no US rating exists")
  void shouldSkipContentRatingWhenNoUsRatingExists() {
    stubMinimalSeriesResponse(
        "1396",
        """
        ,"content_ratings": {"results": [{"iso_3166_1": "GB", "rating": "18"}]}
        """);

    var result = provider.getMetadata(buildSearchResult("1396"), savedLibrary);
    assertThat(found(result).entity().getContentRating()).isNull();
  }

  @Test
  @DisplayName("Should return null runtime when episode run time is absent")
  void shouldReturnNullRuntimeWhenEpisodeRunTimeAbsent() {
    stubMinimalSeriesResponse("1396");

    var result = provider.getMetadata(buildSearchResult("1396"), savedLibrary);
    assertThat(found(result).entity().getRuntime()).isNull();
  }

  @Test
  @DisplayName("Should map only TMDB external ID when IMDB ID is absent")
  void shouldMapOnlyTmdbExternalIdWhenImdbIdIsAbsent() {
    stubMinimalSeriesResponse("1396");

    var result = provider.getMetadata(buildSearchResult("1396"), savedLibrary);
    assertThat(found(result).entity().getExternalIds()).hasSize(1);
    assertThat(
            found(result).entity().getExternalIds().stream()
                .anyMatch(id -> id.getExternalSourceType() == ExternalSourceType.TMDB))
        .isTrue();
  }

  // --- getSeasonDetails() tests ---

  @Test
  @DisplayName("Should return season details with episodes when TMDB returns season response")
  void shouldReturnSeasonDetailsWhenTmdbReturnsSeasonResponse() {
    stubMinimalSeriesResponse("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 3577,
                          "name": "Season 1",
                          "overview": "The first season of Breaking Bad.",
                          "season_number": 1,
                          "air_date": "2008-01-20",
                          "poster_path": "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg",
                          "episodes": [
                            {
                              "id": 62085,
                              "name": "Pilot",
                              "overview": "Walter White is a chemistry genius.",
                              "episode_number": 1,
                              "season_number": 1,
                              "air_date": "2008-01-20",
                              "runtime": 58,
                              "still_path": "/ydlY3iEN5qYVoW0gRgJyBRC9OjI.jpg"
                            },
                            {
                              "id": 62086,
                              "name": "Cat's in the Bag...",
                              "overview": "Walt and Jesse attempt to dispose of evidence.",
                              "episode_number": 2,
                              "season_number": 1,
                              "air_date": "2008-01-27",
                              "runtime": 48,
                              "still_path": "/tjuDU8g7Pv2xSxgvpH1RlyQbFcq.jpg"
                            }
                          ]
                        }
                        """)));

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 1);
    var season = found(result);
    assertThat(season.name()).isEqualTo("Season 1");
    assertThat(season.seasonNumber()).isEqualTo(1);
    assertThat(season.overview()).isEqualTo("The first season of Breaking Bad.");
    assertThat(season.imageSources()).hasSize(1);
    assertThat(season.imageSources().getFirst())
        .isEqualTo(new TmdbImageSource(ImageType.POSTER, "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg"));
    assertThat(season.airDate()).isEqualTo(LocalDate.of(2008, 1, 20));
    assertThat(season.episodes()).hasSize(2);

    var ep1 = season.episodes().get(0);
    assertThat(ep1.episodeNumber()).isEqualTo(1);
    assertThat(ep1.name()).isEqualTo("Pilot");
    assertThat(ep1.overview()).isEqualTo("Walter White is a chemistry genius.");
    assertThat(ep1.imageSources()).hasSize(1);
    assertThat(ep1.imageSources().getFirst())
        .isEqualTo(new TmdbImageSource(ImageType.STILL, "/ydlY3iEN5qYVoW0gRgJyBRC9OjI.jpg"));
    assertThat(ep1.airDate()).isEqualTo(LocalDate.of(2008, 1, 20));
    assertThat(ep1.runtime()).isEqualTo(58);

    var ep2 = season.episodes().get(1);
    assertThat(ep2.episodeNumber()).isEqualTo(2);
    assertThat(ep2.name()).isEqualTo("Cat's in the Bag...");
    assertThat(ep2.runtime()).isEqualTo(48);
  }

  @Test
  @DisplayName("Should report failed fetch when TMDB season details API returns error")
  void shouldReportFailedFetchWhenTmdbSeasonDetailsApiReturnsError() {
    stubMinimalSeriesResponse("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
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

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 1);

    assertThat(result).isInstanceOf(MetadataFetchOutcome.Failed.class);
  }

  @Test
  @DisplayName("Should build season poster image source when TMDB returns poster path")
  void shouldBuildSeasonPosterImageSourceWhenTmdbReturnsPosterPath() {
    stubMinimalSeriesResponse("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 3577,
                          "name": "Season 1",
                          "season_number": 1,
                          "poster_path": "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg",
                          "episodes": []
                        }
                        """)));

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 1);
    assertThat(found(result).imageSources()).hasSize(1);
    assertThat(found(result).imageSources().getFirst())
        .isEqualTo(new TmdbImageSource(ImageType.POSTER, "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg"));
  }

  @Test
  @DisplayName("Should build episode still image source when TMDB returns still path")
  void shouldBuildEpisodeStillImageSourceWhenTmdbReturnsStillPath() {
    stubMinimalSeriesResponse("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 3577,
                          "name": "Season 1",
                          "season_number": 1,
                          "episodes": [
                            {
                              "id": 62085,
                              "name": "Pilot",
                              "episode_number": 1,
                              "season_number": 1,
                              "still_path": "/ydlY3iEN5qYVoW0gRgJyBRC9OjI.jpg"
                            }
                          ]
                        }
                        """)));

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 1);
    var ep1 = found(result).episodes().getFirst();
    assertThat(ep1.imageSources()).hasSize(1);
    assertThat(ep1.imageSources().getFirst())
        .isEqualTo(new TmdbImageSource(ImageType.STILL, "/ydlY3iEN5qYVoW0gRgJyBRC9OjI.jpg"));
  }

  @Test
  @DisplayName("Should return empty season image sources when poster path is null")
  void shouldReturnEmptySeasonImageSourcesWhenPosterPathIsNull() {
    stubMinimalSeriesResponse("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 3577,
                          "name": "Season 1",
                          "season_number": 1,
                          "episodes": []
                        }
                        """)));

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 1);
    assertThat(found(result).imageSources()).isEmpty();
  }

  @Test
  @DisplayName("Should return empty episode image sources when still path is null")
  void shouldReturnEmptyEpisodeImageSourcesWhenStillPathIsNull() {
    stubMinimalSeriesResponse("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/1"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 3577,
                          "name": "Season 1",
                          "season_number": 1,
                          "episodes": [
                            {
                              "id": 62085,
                              "name": "Pilot",
                              "episode_number": 1,
                              "season_number": 1
                            }
                          ]
                        }
                        """)));

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 1);
    var ep1 = found(result).episodes().getFirst();
    assertThat(ep1.imageSources()).isEmpty();
  }

  @Test
  @DisplayName("Should skip season API call when season not in summaries")
  void shouldSkipSeasonApiCallWhenSeasonNotInSummaries() {
    stubSeriesResponseWithSeasons("1396");

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396/season/99"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 99999,
                          "name": "Season 99",
                          "season_number": 99,
                          "episodes": []
                        }
                        """)));

    provider.getMetadata(buildSearchResult("1396"), savedLibrary);

    var result = provider.getSeasonDetails(savedLibrary.getId(), "1396", 99);

    assertThat(result).isInstanceOf(MetadataFetchOutcome.NotFound.class);
  }

  // --- Helpers ---

  private RemoteSearchResult requireFound(MetadataSearchOutcome outcome) {
    assertThat(outcome).isInstanceOf(Found.class);
    return ((Found) outcome).result();
  }

  private MetadataResult<Series> getFullMetadataResult() {
    stubFullSeriesResponse();
    var result = provider.getMetadata(buildSearchResult("1396"), savedLibrary);
    return found(result);
  }

  private Series getMetadataFromFullResponse() {
    return getFullMetadataResult().entity();
  }

  private RemoteSearchResult buildSearchResult(String externalId) {
    return RemoteSearchResult.builder()
        .title("Breaking Bad")
        .externalId(externalId)
        .externalSourceType(ExternalSourceType.TMDB)
        .build();
  }

  private void stubMinimalSeriesResponse(String seriesId) {
    stubMinimalSeriesResponse(seriesId, "");
  }

  private void stubMinimalSeriesResponse(String seriesId, String additionalJson) {
    var body =
        """
        {
          "id": %s,
          "name": "Breaking Bad",
          "original_name": "Breaking Bad",
          "first_air_date": "2008-01-20",
          "overview": "A chemistry teacher.",
          "popularity": 150.0,
          "vote_count": 12000,
          "vote_average": 8.9%s
        }
        """
            .formatted(seriesId, additionalJson);

    wireMock.stubFor(
        get(urlPathEqualTo("/tv/" + seriesId))
            .withQueryParam("append_to_response", equalTo("content_ratings,credits,external_ids"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)));
  }

  private void stubSeriesResponseWithSeasons(String seriesId) {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/" + seriesId))
            .withQueryParam("append_to_response", equalTo("content_ratings,credits,external_ids"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": %s,
                          "name": "Breaking Bad",
                          "original_name": "Breaking Bad",
                          "first_air_date": "2008-01-20",
                          "overview": "A chemistry teacher.",
                          "seasons": [
                            {
                              "id": 3577,
                              "name": "Season 1",
                              "season_number": 1,
                              "air_date": "2008-01-20",
                              "episode_count": 7
                            }
                          ]
                        }
                        """
                            .formatted(seriesId))));
  }

  private void stubTextSearchResult(String name, int id) {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo(name))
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
                              "id": %d,
                              "name": "%s",
                              "original_name": "%s",
                              "first_air_date": "2024-01-01",
                              "popularity": 50.0,
                              "vote_count": 100,
                              "vote_average": 7.0
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """
                            .formatted(id, name, name))));
  }

  private void stubFullSeriesResponse() {
    wireMock.stubFor(
        get(urlPathEqualTo("/tv/1396"))
            .withQueryParam("append_to_response", equalTo("content_ratings,credits,external_ids"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 1396,
                          "name": "Breaking Bad",
                          "original_name": "Breaking Bad",
                          "overview": "A chemistry teacher diagnosed with inoperable lung cancer.",
                          "tagline": "All Hail the King.",
                          "first_air_date": "2008-01-20",
                          "backdrop_path": "/zzWGRQUhBaS2eSBzNkwpT2hKZVh.jpg",
                          "poster_path": "/ggFHVNu6YYI5L9pCfOacjizRGt.jpg",
                          "popularity": 150.0,
                          "vote_average": 8.9,
                          "vote_count": 12000,
                          "episode_run_time": [45, 49],
                          "genres": [
                            {"id": 18, "name": "Drama"},
                            {"id": 80, "name": "Crime"}
                          ],
                          "credits": {
                            "id": 1396,
                            "cast": [
                              {
                                "id": 17419,
                                "name": "Bryan Cranston",
                                "character": "Walter White",
                                "order": 0,
                                "adult": false,
                                "gender": 2,
                                "popularity": 50.0,
                                "profile_path": "/7Jahy5LZX2Fo8fGJltMreAI49hC.jpg"
                              },
                              {
                                "id": 84497,
                                "name": "Aaron Paul",
                                "character": "Jesse Pinkman",
                                "order": 1,
                                "adult": false,
                                "gender": 2,
                                "popularity": 40.0
                              }
                            ],
                            "crew": [
                              {
                                "id": 66633,
                                "name": "Vince Gilligan",
                                "job": "Director",
                                "department": "Directing",
                                "adult": false,
                                "gender": 2,
                                "popularity": 30.0
                              }
                            ]
                          },
                          "content_ratings": {
                            "results": [
                              {
                                "iso_3166_1": "US",
                                "rating": "TV-MA"
                              }
                            ]
                          },
                          "external_ids": {
                            "imdb_id": "tt0903747"
                          },
                          "production_companies": [
                            {
                              "id": 2605,
                              "name": "High Bridge Entertainment",
                              "origin_country": "US",
                              "logo_path": "/8M99Dkt23MjQMTTWukq4m5XsEuo.png"
                            }
                          ],
                          "seasons": [
                            {
                              "id": 3577,
                              "name": "Season 1",
                              "overview": "The first season.",
                              "season_number": 1,
                              "air_date": "2008-01-20",
                              "poster_path": "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg",
                              "episode_count": 7
                            }
                          ]
                        }
                        """)));
  }
}
