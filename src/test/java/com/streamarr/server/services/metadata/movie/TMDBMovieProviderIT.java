package com.streamarr.server.services.metadata.movie;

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
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.InvalidNullException;

@Tag("IntegrationTest")
@DisplayName("TMDB Movie Provider Integration Tests")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TMDBMovieProviderIT {

  private final WireMockServer wireMock = new WireMockServer(wireMockConfig().dynamicPort());

  private TMDBMovieProvider provider;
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
    provider = new TMDBMovieProvider(httpService, new TmdbSearchDelegate(httpService));
    savedLibrary = LibraryFixtureCreator.buildFakeLibrary();
  }

  @AfterAll
  void stopWireMock() {
    wireMock.stop();
  }

  @BeforeEach
  void resetStubs() {
    wireMock.resetAll();
  }

  // --- search() tests ---

  @Test
  @DisplayName("Should return remote search result when TMDB returns results")
  void shouldReturnRemoteSearchResultWhenTmdbReturnsResults() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo("Inception"))
            .withQueryParam("year", equalTo("2010"))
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
                              "id": 27205,
                              "title": "Inception",
                              "release_date": "2010-07-16",
                              "adult": false,
                              "popularity": 85.0,
                              "vote_count": 30000,
                              "vote_average": 8.4,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var result =
        provider.search(VideoFileParserResult.builder().title("Inception").year("2010").build());

    var found = requireFound(result);
    assertThat(found.title()).isEqualTo("Inception");
    assertThat(found.externalId()).isEqualTo("27205");
    assertThat(found.externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
  }

  @Test
  @DisplayName("Should return not found when TMDB returns no results")
  void shouldReturnNotFoundWhenTmdbReturnsNoResults() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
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

    var result =
        provider.search(VideoFileParserResult.builder().title("Nonexistent Movie").build());

    assertThat(result).isInstanceOf(NotFound.class);
  }

  @Test
  @DisplayName("Should return unavailable when TMDB search API returns error")
  void shouldReturnUnavailableWhenTmdbSearchApiReturnsError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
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
  @DisplayName("Should return unavailable when TMDB search API error body is JSON null")
  void shouldReturnUnavailableWhenTmdbSearchApiErrorBodyIsJsonNull() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(500)
                    .withHeader("Content-Type", "application/json")
                    .withBody("null")));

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
                          assertThat(failure)
                              .hasMessageContaining("Unparseable error response body");
                        }));
  }

  @Test
  @DisplayName("Should return unavailable when TMDB search API returns a non-JSON error")
  void shouldReturnUnavailableWhenTmdbSearchApiReturnsNonJsonError() {
    var errorBody = "Gateway    Timeout " + "x".repeat(240) + " TRAILING_SENSITIVE_DIAGNOSTIC";
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(504)
                    .withHeader("Content-Type", "text/plain")
                    .withBody(errorBody)));

    var result = provider.search(VideoFileParserResult.builder().title("Test").build());

    assertThat(result)
        .isInstanceOfSatisfying(
            TemporarilyUnavailable.class,
            unavailable ->
                assertThat(unavailable.cause())
                    .isInstanceOfSatisfying(
                        TmdbApiException.class,
                        failure -> {
                          assertThat(failure.getStatusCode()).isEqualTo(504);
                          assertThat(failure).hasMessageContaining("Gateway Timeout");
                          assertThat(failure).hasMessageNotContaining("Gateway    Timeout");
                          assertThat(failure)
                              .hasMessageNotContaining("TRAILING_SENSITIVE_DIAGNOSTIC");
                        }));
  }

  @Test
  @DisplayName("Should return unavailable when TMDB text search endpoint returns not found")
  void shouldReturnUnavailableWhenTmdbTextSearchEndpointReturnsNotFound() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(404)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "status_message": "Search endpoint unavailable.",
                          "success": false,
                          "status_code": 34
                        }
                        """)));

    var result = provider.search(VideoFileParserResult.builder().title("Missing Movie").build());

    assertThat(result)
        .isInstanceOfSatisfying(
            TemporarilyUnavailable.class,
            unavailable ->
                assertThat(unavailable.cause())
                    .isInstanceOfSatisfying(
                        TmdbApiException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(404)));
  }

  @Test
  @DisplayName("Should return unavailable when TMDB search API returns malformed success body")
  void shouldReturnUnavailableWhenTmdbSearchApiReturnsMalformedSuccessBody() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("not-json")));

    var result = provider.search(VideoFileParserResult.builder().title("Test").build());

    assertThat(result)
        .isInstanceOfSatisfying(
            TemporarilyUnavailable.class,
            unavailable ->
                assertThat(unavailable.cause())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("decode TMDB response body"));
  }

  @Test
  @DisplayName("Should return unavailable when TMDB search API returns JSON null")
  void shouldReturnUnavailableWhenTmdbSearchApiReturnsJsonNull() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("null")));

    var result = provider.search(VideoFileParserResult.builder().title("Test").build());

    assertThat(result)
        .isInstanceOfSatisfying(
            TemporarilyUnavailable.class,
            unavailable ->
                assertThat(unavailable.cause())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("decode TMDB response body"));
  }

  @Test
  @DisplayName(
      "Should match a movie by an alternative title when TMDB lists it under another title")
  void shouldMatchAMovieByAnAlternativeTitleWhenTmdbListsItUnderAnotherTitle() {
    stubSearchListingRenamedMovie();
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/501/alternative_titles"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 501,
                          "titles": [
                            { "iso_3166_1": "FR", "title": "Le Port silencieux", "type": "" },
                            { "iso_3166_1": "US", "title": "The Silent Harbor", "type": "" }
                          ]
                        }
                        """)));

    var result =
        provider.search(
            VideoFileParserResult.builder().title("The Silent Harbor").year("2019").build());

    var found = requireFound(result);
    assertThat(found.externalId()).isEqualTo("501");
    assertThat(found.title()).isEqualTo("Moonlit Crossing");
  }

  @Test
  @DisplayName("Should report a retryable failure when TMDB lists a null alternative title")
  void shouldReportARetryableFailureWhenTmdbListsANullAlternativeTitle() {
    stubSearchListingRenamedMovie();
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/501/alternative_titles"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        { "id": 501, "titles": [null] }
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

  private void stubSearchListingRenamedMovie() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo("The Silent Harbor"))
            .withQueryParam("year", equalTo("2019"))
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
                              "id": 501,
                              "title": "Moonlit Crossing",
                              "original_title": "静かな港",
                              "release_date": "2019-05-10"
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));
  }

  @Test
  @DisplayName("Should find movie by IMDB external ID when external ID provided")
  void shouldFindMovieByImdbExternalIdWhenExternalIdProvided() {
    wireMock.stubFor(
        get(urlPathEqualTo("/find/tt1375666"))
            .withQueryParam("external_source", equalTo("imdb_id"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "movie_results": [
                            {
                              "id": 27205,
                              "title": "Inception",
                              "release_date": "2010-07-16",
                              "adult": false,
                              "popularity": 85.0,
                              "vote_count": 30000,
                              "vote_average": 8.4
                            }
                          ]
                        }
                        """)));

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Inception")
                .externalId("tt1375666")
                .externalSource(ExternalSourceType.IMDB)
                .build());

    var found = requireFound(result);
    assertThat(found.title()).isEqualTo("Inception");
    assertThat(found.externalId()).isEqualTo("27205");
    assertThat(found.externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
  }

  @Test
  @DisplayName("Should return direct result when TMDB movie external ID provided")
  void shouldReturnDirectResultWhenTmdbMovieExternalIdProvided() {
    stubMinimalMovieResponse("27205");

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Inception")
                .externalId("27205")
                .externalSource(ExternalSourceType.TMDB)
                .build());

    var found = requireFound(result);
    assertThat(found.externalId()).isEqualTo("27205");
    assertThat(found.title()).isEqualTo("Inception");
    assertThat(found.externalSourceType()).isEqualTo(ExternalSourceType.TMDB);
  }

  @Test
  @DisplayName("Should fall back to text search when find by external ID returns no movie results")
  void shouldFallBackToTextSearchWhenFindByExternalIdReturnsNoMovieResults() {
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
                          "movie_results": []
                        }
                        """)));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo("Some Movie"))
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
                              "id": 8888,
                              "title": "Some Movie",
                              "release_date": "2022-01-01",
                              "adult": false,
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
                .title("Some Movie")
                .externalId("tt9999999")
                .externalSource(ExternalSourceType.IMDB)
                .build());

    var found = requireFound(result);
    assertThat(found.title()).isEqualTo("Some Movie");
    assertThat(found.externalId()).isEqualTo("8888");
  }

  @Test
  @DisplayName("Should fall back to text search when external source is not in TMDB source map")
  void shouldFallBackToTextSearchWhenExternalSourceIsNotInTmdbSourceMap() {
    stubTextSearchResult("Test Movie", 77777);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Test Movie")
                .externalId("12345")
                .externalSource(ExternalSourceType.OMDB)
                .build());

    assertThat(requireFound(result).title()).isEqualTo("Test Movie");
  }

  @Test
  @DisplayName("Should fall back to text search when find endpoint returns server error")
  void shouldFallBackToTextSearchWhenFindEndpointReturnsServerError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/find/tt1234567")).willReturn(aResponse().withStatus(500)));

    stubTextSearchResult("Fallback Movie", 99999);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Fallback Movie")
                .externalId("tt1234567")
                .externalSource(ExternalSourceType.IMDB)
                .build());

    assertThat(requireFound(result).title()).isEqualTo("Fallback Movie");
  }

  @Test
  @DisplayName("Should fall back to text search when direct TMDB lookup returns server error")
  void shouldFallBackToTextSearchWhenDirectTmdbLookupReturnsServerError() {
    wireMock.stubFor(get(urlPathEqualTo("/movie/99999")).willReturn(aResponse().withStatus(500)));

    stubTextSearchResult("Fallback Movie", 88888);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Fallback Movie")
                .externalId("99999")
                .externalSource(ExternalSourceType.TMDB)
                .build());

    assertThat(requireFound(result).title()).isEqualTo("Fallback Movie");
  }

  @Test
  @DisplayName("Should return text search result when direct TMDB ID does not exist")
  void shouldReturnTextSearchResultWhenDirectTmdbIdDoesNotExist() {
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/99999"))
            .willReturn(
                aResponse()
                    .withStatus(404)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "status_message": "The resource you requested could not be found.",
                          "success": false,
                          "status_code": 34
                        }
                        """)));
    stubTextSearchResult("Recovered Movie", 12345);

    var result =
        provider.search(
            VideoFileParserResult.builder()
                .title("Recovered Movie")
                .externalId("99999")
                .externalSource(ExternalSourceType.TMDB)
                .build());

    assertThat(requireFound(result).externalId()).isEqualTo("12345");
  }

  // --- getMetadata() tests ---

  @Test
  @DisplayName("Should map basic fields when TMDB returns full response")
  void shouldMapBasicFieldsWhenTmdbReturnsFullResponse() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getTitle()).isEqualTo("Inception");
    assertThat(movie.getTagline()).isEqualTo("Your mind is the scene of the crime.");
    assertThat(movie.getSummary())
        .isEqualTo("A thief who steals corporate secrets through dream-sharing technology.");
    assertThat(movie.getReleaseDate()).isEqualTo(LocalDate.of(2010, 7, 16));
  }

  @Test
  @DisplayName("Should map content rating when TMDB returns full response")
  void shouldMapContentRatingWhenTmdbReturnsFullResponse() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getContentRating()).isNotNull();
    assertThat(movie.getContentRating().system()).isEqualTo("MPAA");
    assertThat(movie.getContentRating().value()).isEqualTo("PG-13");
    assertThat(movie.getContentRating().country()).isEqualTo("US");
  }

  @Test
  @DisplayName("Should map TMDB and IMDB external IDs when TMDB returns full response")
  void shouldMapExternalIdsWhenTmdbReturnsFullResponse() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getExternalIds()).hasSize(2);
    assertThat(movie.getExternalIds())
        .extracting("externalSourceType")
        .containsExactlyInAnyOrder(ExternalSourceType.TMDB, ExternalSourceType.IMDB);
  }

  @Test
  @DisplayName("Should map cast in order when TMDB returns full response")
  void shouldMapCastInOrderWhenTmdbReturnsFullResponse() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getCast()).hasSize(2);
    assertThat(movie.getCast().get(0).getName()).isEqualTo("Leonardo DiCaprio");
    assertThat(movie.getCast().get(0).getSourceId()).isEqualTo("6193");
    assertThat(movie.getCast().get(1).getName()).isEqualTo("Tom Hardy");
  }

  @Test
  @DisplayName("Should map studios when TMDB returns full response")
  void shouldMapStudiosWhenTmdbReturnsFullResponse() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getStudios()).hasSize(1);
    assertThat(movie.getStudios().iterator().next().getName()).isEqualTo("Legendary Entertainment");
    assertThat(movie.getStudios().iterator().next().getSourceId()).isEqualTo("923");
  }

  @Test
  @DisplayName("Should associate library when TMDB returns full response")
  void shouldAssociateLibraryWhenTmdbReturnsFullResponse() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getLibrary()).isEqualTo(savedLibrary);
  }

  @Test
  @DisplayName("Should map only TMDB external ID when IMDB ID is blank")
  void shouldMapOnlyTmdbExternalIdWhenImdbIdIsBlank() {
    stubMinimalMovieResponse(
        "27205",
        """
        ,"imdb_id": ""
        """);

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    assertThat(found(result).entity().getExternalIds()).hasSize(1);
    assertThat(
            found(result).entity().getExternalIds().stream()
                .anyMatch(id -> id.getExternalSourceType() == ExternalSourceType.TMDB))
        .isTrue();
  }

  @Test
  @DisplayName("Should skip content rating when no US certification exists")
  void shouldSkipContentRatingWhenNoUsCertificationExists() {
    stubMinimalMovieResponse(
        "27205",
        """
        ,"release_dates": {"results": [{"iso_3166_1": "GB", "release_dates": [{"certification": "15", "release_date": "2010-07-16T00:00:00.000Z", "type": 3}]}]}
        """);

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    assertThat(found(result).entity().getContentRating()).isNull();
  }

  @Test
  @DisplayName("Should normalize only the sort title when TMDB returns an accented title")
  void shouldNormalizeOnlyTheSortTitleWhenTmdbReturnsAnAccentedTitle() {
    stubMinimalMovieResponse(
        "27205",
        """
        ,"title": "The Élite Harbor"
        """);

    var movie = found(provider.getMetadata(buildSearchResult("27205"), savedLibrary)).entity();

    assertThat(movie.getTitle()).isEqualTo("The Élite Harbor");
    assertThat(movie.getTitleSort()).isEqualTo("Elite Harbor, The");
  }

  @ParameterizedTest
  @ValueSource(strings = {"\u00C0 bout de souffle", "A\u0300 bout de souffle"})
  @DisplayName("Should keep an accented first word in place when it folds to an article")
  void shouldKeepAccentedFirstWordInPlaceWhenItFoldsToAnArticle(String title) {
    stubMinimalMovieResponse("27205", ",\"title\": \"" + title + "\"");

    var movie = found(provider.getMetadata(buildSearchResult("27205"), savedLibrary)).entity();

    assertThat(movie.getTitle()).isEqualTo(title);
    assertThat(movie.getTitleSort()).isEqualTo("A bout de souffle");
  }

  @Test
  @DisplayName("Should handle null credits when credits absent from response")
  void shouldHandleNullCreditsWhenCreditsAbsentFromResponse() {
    stubMinimalMovieResponse("27205");

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    assertThat(found(result).entity().getCast()).isEmpty();
  }

  @Test
  @DisplayName("Should handle null releases when releases absent from response")
  void shouldHandleNullReleasesWhenReleasesAbsentFromResponse() {
    stubMinimalMovieResponse("27205");

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    assertThat(found(result).entity().getContentRating()).isNull();
  }

  @Test
  @DisplayName("Should handle null production companies when companies absent from response")
  void shouldHandleNullProductionCompaniesWhenCompaniesAbsentFromResponse() {
    stubMinimalMovieResponse("27205");

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    assertThat(found(result).entity().getStudios()).isEmpty();
  }

  @Test
  @DisplayName("Should have null release date when TMDB response has blank release date")
  void shouldHaveNullReleaseDateWhenResponseHasBlankReleaseDate() {
    stubMinimalMovieResponse(
        "27205",
        """
        ,"release_date": ""
        """);

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    assertThat(found(result).entity().getReleaseDate()).isNull();
  }

  @Test
  @DisplayName("Should report failed fetch when TMDB metadata API returns error")
  void shouldReportFailedFetchWhenTmdbMetadataApiReturnsError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/27205"))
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

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);

    assertThat(result).isInstanceOf(MetadataFetchOutcome.Failed.class);
  }

  @Test
  @DisplayName("Should report failed fetch when TMDB metadata API returns a non-JSON error")
  void shouldReportFailedFetchWhenTmdbMetadataApiReturnsNonJsonError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/27205"))
            .willReturn(
                aResponse()
                    .withStatus(504)
                    .withHeader("Content-Type", "text/plain")
                    .withBody("Gateway Timeout")));

    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);

    assertThat(result).isInstanceOf(MetadataFetchOutcome.Failed.class);
  }

  @Test
  @DisplayName(
      "Should map original title and compute title sort when TMDB response includes original title")
  void shouldMapOriginalTitleAndComputeTitleSortWhenResponseIncludesOriginalTitle() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getOriginalTitle()).isEqualTo("Inception");
    assertThat(movie.getTitleSort()).isEqualTo("Inception");
  }

  @Test
  @DisplayName("Should map genres when TMDB response includes genres")
  void shouldMapGenresWhenResponseIncludesGenres() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getGenres()).hasSize(2);
    assertThat(movie.getGenres()).extracting("name").containsExactlyInAnyOrder("Action", "Sci-Fi");
  }

  @Test
  @DisplayName("Should map directors when TMDB response includes crew")
  void shouldMapDirectorsWhenResponseIncludesCrew() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getDirectors()).hasSize(1);
    assertThat(movie.getDirectors().get(0).getName()).isEqualTo("Christopher Nolan");
    assertThat(movie.getDirectors().get(0).getSourceId()).isEqualTo("525");
  }

  @Test
  @DisplayName("Should map runtime when TMDB response includes runtime")
  void shouldMapRuntimeWhenResponseIncludesRuntime() {
    var movie = getMetadataFromFullResponse();

    assertThat(movie.getRuntime()).isEqualTo(148);
  }

  @Test
  @DisplayName("Should build person image sources when TMDB response includes cast profile path")
  void shouldBuildPersonImageSourcesWhenResponseIncludesCastProfilePath() {
    var result = getFullMetadataResult();

    assertThat(result.personImageSources()).containsKey("6193");
    var sources = result.personImageSources().get("6193");
    assertThat(sources).hasSize(1);
    assertThat(sources.getFirst()).isInstanceOf(TmdbImageSource.class);
    var tmdbSource = (TmdbImageSource) sources.getFirst();
    assertThat(tmdbSource.imageType()).isEqualTo(ImageType.PROFILE);
    assertThat(tmdbSource.pathFragment()).isEqualTo("/wo2hJpn04vbtmh0B9utCFdsQhxM.jpg");
  }

  @Test
  @DisplayName("Should build company image sources when TMDB response includes company logo path")
  void shouldBuildCompanyImageSourcesWhenResponseIncludesCompanyLogoPath() {
    var result = getFullMetadataResult();

    assertThat(result.companyImageSources()).containsKey("923");
    var sources = result.companyImageSources().get("923");
    assertThat(sources).hasSize(1);
    var tmdbSource = (TmdbImageSource) sources.getFirst();
    assertThat(tmdbSource.imageType()).isEqualTo(ImageType.LOGO);
    assertThat(tmdbSource.pathFragment()).isEqualTo("/8M99Dkt23MjQMTTWukq4m5XsEuo.png");
  }

  @Test
  @DisplayName("Should build image sources when TMDB response includes backdrop and poster paths")
  void shouldBuildImageSourcesWhenResponseIncludesBackdropAndPosterPaths() {
    var result = getFullMetadataResult();

    assertThat(result.imageSources()).hasSize(2);
    assertThat(result.imageSources())
        .anyMatch(s ->
            s instanceof TmdbImageSource t
                && t.imageType() == ImageType.POSTER
                && "/oYuLEt3zVCKq57qu2F8dT7NIa6f.jpg".equals(t.pathFragment()))
        .anyMatch(s ->
            s instanceof TmdbImageSource t
                && t.imageType() == ImageType.BACKDROP
                && "/s3TBrRGB1iav7gFOCNx3H31MoES.jpg".equals(t.pathFragment()));
  }

  // --- Helpers ---

  private RemoteSearchResult requireFound(MetadataSearchOutcome outcome) {
    assertThat(outcome).isInstanceOf(Found.class);
    return ((Found) outcome).result();
  }

  private MetadataResult<Movie> getFullMetadataResult() {
    stubFullMovieResponse();
    var result = provider.getMetadata(buildSearchResult("27205"), savedLibrary);
    return found(result);
  }

  private Movie getMetadataFromFullResponse() {
    return getFullMetadataResult().entity();
  }

  private RemoteSearchResult buildSearchResult(String externalId) {
    return RemoteSearchResult.builder()
        .title("Inception")
        .externalId(externalId)
        .externalSourceType(ExternalSourceType.TMDB)
        .build();
  }

  private void stubMinimalMovieResponse(String movieId) {
    stubMinimalMovieResponse(movieId, "");
  }

  private void stubMinimalMovieResponse(String movieId, String additionalJson) {
    var body =
        """
        {
          "id": %s,
          "title": "Inception",
          "release_date": "2010-07-16",
          "adult": false,
          "popularity": 85.0,
          "vote_count": 30000,
          "vote_average": 8.4,
          "video": false%s
        }
        """
            .formatted(movieId, additionalJson);

    wireMock.stubFor(
        get(urlPathEqualTo("/movie/" + movieId))
            .withQueryParam("append_to_response", equalTo("credits,release_dates"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)));
  }

  private void stubTextSearchResult(String title, int id) {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo(title))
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
                              "title": "%s",
                              "release_date": "2024-01-01",
                              "adult": false,
                              "popularity": 50.0,
                              "vote_count": 100,
                              "vote_average": 7.0
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """
                            .formatted(id, title))));
  }

  private void stubFullMovieResponse() {
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/27205"))
            .withQueryParam("append_to_response", equalTo("credits,release_dates"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 27205,
                          "title": "Inception",
                          "adult": false,
                          "backdrop_path": "/s3TBrRGB1iav7gFOCNx3H31MoES.jpg",
                          "poster_path": "/oYuLEt3zVCKq57qu2F8dT7NIa6f.jpg",
                          "overview": "A thief who steals corporate secrets through dream-sharing technology.",
                          "tagline": "Your mind is the scene of the crime.",
                          "release_date": "2010-07-16",
                          "runtime": 148,
                          "budget": 160000000,
                          "revenue": 836800000,
                          "popularity": 85.0,
                          "vote_average": 8.4,
                          "vote_count": 30000,
                          "video": false,
                          "status": "Released",
                          "original_title": "Inception",
                          "imdb_id": "tt1375666",
                          "genres": [
                            {"id": 28, "name": "Action"},
                            {"id": 878, "name": "Sci-Fi"}
                          ],
                          "credits": {
                            "id": 27205,
                            "cast": [
                              {
                                "id": 6193,
                                "name": "Leonardo DiCaprio",
                                "character": "Cobb",
                                "order": 0,
                                "cast_id": 1,
                                "credit_id": "52fe4534c3a36847f80a7cd1",
                                "adult": false,
                                "gender": 2,
                                "popularity": 50.0,
                                "profile_path": "/wo2hJpn04vbtmh0B9utCFdsQhxM.jpg"
                              },
                              {
                                "id": 2524,
                                "name": "Tom Hardy",
                                "character": "Eames",
                                "order": 1,
                                "cast_id": 5,
                                "credit_id": "52fe4534c3a36847f80a7cdb",
                                "adult": false,
                                "gender": 2,
                                "popularity": 40.0
                              }
                            ],
                            "crew": [
                              {
                                "id": 525,
                                "name": "Christopher Nolan",
                                "job": "Director",
                                "department": "Directing",
                                "credit_id": "52fe4534c3a36847f80a7ce5",
                                "adult": false,
                                "gender": 2,
                                "popularity": 30.0
                              }
                            ]
                          },
                          "release_dates": {
                            "results": [
                              {
                                "iso_3166_1": "US",
                                "release_dates": [
                                  {
                                    "certification": "PG-13",
                                    "release_date": "2010-07-16T00:00:00.000Z",
                                    "type": 3,
                                    "note": ""
                                  }
                                ]
                              }
                            ]
                          },
                          "production_companies": [
                            {
                              "id": 923,
                              "name": "Legendary Entertainment",
                              "origin_country": "US",
                              "logo_path": "/8M99Dkt23MjQMTTWukq4m5XsEuo.png"
                            }
                          ]
                        }
                        """)));
  }
}
