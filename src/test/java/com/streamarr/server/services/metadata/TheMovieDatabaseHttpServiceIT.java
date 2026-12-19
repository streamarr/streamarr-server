package com.streamarr.server.services.metadata;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mizosoft.methanol.HttpCache;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.streamarr.server.AbstractWireMockIntegrationTest;
import com.streamarr.server.exceptions.ImageDownloadException;
import com.streamarr.server.services.metadata.tmdb.TmdbApiException;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResult;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResults;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import com.streamarr.server.support.BoundedTask;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

@Tag("IntegrationTest")
@DisplayName("TMDB HTTP Service Integration Tests")
class TheMovieDatabaseHttpServiceIT extends AbstractWireMockIntegrationTest {

  private static final int DOWNLOAD_LIMIT_BYTES = 50 * 1024 * 1024;
  // Longer than the 2 s ceiling of the backoff the client uses when no Retry-After arrives, so a
  // client that ignored the header would retry too early.
  private static final Duration RETRY_AFTER = Duration.ofSeconds(3);

  @DynamicPropertySource
  static void configureRequestTimeout(DynamicPropertyRegistry registry) {
    registry.add("tmdb.api.request-timeout-seconds", () -> "2");
  }

  @Autowired private TheMovieDatabaseHttpService service;

  @Autowired private HttpCache tmdbHttpCache;

  @Autowired
  @Qualifier("tmdb")
  private HttpClient tmdbClient;

  @Autowired
  @Qualifier("tmdbImage")
  private HttpClient tmdbImageClient;

  @Autowired private ObjectMapper objectMapper;

  @Autowired private Clock clock;

  @BeforeEach
  void resetStubs() throws IOException {
    wireMock.resetAll();
    tmdbHttpCache.clear();
  }

  @ParameterizedTest
  @CsvSource({
    "De\u0301ja\u0300 Vu, Déjà Vu, D%C3%A9j%C3%A0%20Vu",
    "Déjà Vu, Déjà Vu, D%C3%A9j%C3%A0%20Vu",
    "Inception, Inception, Inception",
    "Movie ½, Movie ½, Movie%20%C2%BD",
    "Ｆｉｌｍ, Ｆｉｌｍ, %EF%BC%A6%EF%BD%89%EF%BD%8C%EF%BD%8D",
    "Cafe\u0301 ½ Ａ, Café ½ Ａ, Caf%C3%A9%20%C2%BD%20%EF%BC%A1"
  })
  @DisplayName("Should compose only canonical title characters when searching movies and series")
  void shouldComposeOnlyCanonicalTitleCharactersWhenSearchingMoviesAndSeries(
      String title, String expectedTitle, String encodedTitle) throws Exception {
    for (var path : List.of("/search/movie", "/search/tv")) {
      wireMock.stubFor(
          get(urlPathEqualTo(path))
              .willReturn(
                  aResponse()
                      .withHeader("Content-Type", "application/json")
                      .withBody(
                          """
                          {"page": 1, "results": [], "total_results": 0, "total_pages": 0}
                          """)));
    }

    var parserResult = VideoFileParserResult.builder().title(title).year("2006").build();

    service.searchForMovie(parserResult);
    service.searchForTvSeries(parserResult);

    assertThat(wireMock.getAllServeEvents())
        .hasSize(2)
        .allSatisfy(event -> {
          var request = event.getRequest();
          assertThat(request.queryParameter("query").firstValue()).isEqualTo(expectedTitle);
          assertThat(URI.create(request.getUrl()).getRawQuery()).contains("query=" + encodedTitle);
        });
    assertThat(parserResult.title()).isEqualTo(title);
  }

  @Test
  @DisplayName("Should return search results when searching with title and year")
  void shouldReturnSearchResultsWhenSearchingWithTitleAndYear() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo("Inception"))
            .withQueryParam("year", equalTo("2010"))
            .withHeader("Authorization", equalTo("Bearer test-api-token"))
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

    var parserResult = VideoFileParserResult.builder().title("Inception").year("2010").build();

    var results = service.searchForMovie(parserResult);

    assertThat(results.getResults()).hasSize(1);
    assertThat(results.getResults().getFirst().getTitle()).isEqualTo("Inception");
    assertThat(results.getResults().getFirst().getId()).isEqualTo(27205);
    assertThat(results.getTotalResults()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should search successfully when year is blank")
  void shouldReturnSearchResultsWhenYearIsBlank() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo("About Time"))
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
                              "id": 122906,
                              "title": "About Time",
                              "release_date": "2013-09-04",
                              "adult": false,
                              "popularity": 50.0,
                              "vote_count": 5000,
                              "vote_average": 7.8,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var parserResult = VideoFileParserResult.builder().title("About Time").year("").build();

    var results = service.searchForMovie(parserResult);

    assertThat(results.getResults()).hasSize(1);
    assertThat(results.getResults().getFirst().getTitle()).isEqualTo("About Time");
  }

  @Test
  @DisplayName("Should return movie metadata with nested credits and releases")
  void shouldReturnMovieWithNestedDataWhenGettingMetadataById() throws Exception {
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
                          "imdb_id": "tt1375666",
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
                                "popularity": 50.0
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
                              "origin_country": "US"
                            }
                          ]
                        }
                        """)));

    var movie = service.getMovieMetadata("27205");

    assertThat(movie.getTitle()).isEqualTo("Inception");
    assertThat(movie.getRuntime()).isEqualTo(148);
    assertThat(movie.getImdbId()).isEqualTo("tt1375666");
    assertThat(movie.getTagline()).isEqualTo("Your mind is the scene of the crime.");
    assertThat(movie.getCredits().getCast()).hasSize(1);
    assertThat(movie.getCredits().getCast().getFirst().getName()).isEqualTo("Leonardo DiCaprio");
    assertThat(movie.getCredits().getCrew()).hasSize(1);
    assertThat(movie.getCredits().getCrew().getFirst().getJob()).isEqualTo("Director");
    assertThat(movie.getReleaseDates().getResults()).hasSize(1);
    assertThat(movie.getReleaseDates().getResults().getFirst().getIso31661()).isEqualTo("US");
    assertThat(movie.getReleaseDates().getResults().getFirst().getReleaseDates()).hasSize(1);
    assertThat(
            movie
                .getReleaseDates()
                .getResults()
                .getFirst()
                .getReleaseDates()
                .getFirst()
                .getCertification())
        .isEqualTo("PG-13");
    assertThat(movie.getProductionCompanies()).hasSize(1);
    assertThat(movie.getProductionCompanies().getFirst().getName())
        .isEqualTo("Legendary Entertainment");
  }

  @Test
  @DisplayName("Should return movie credits from standalone credits endpoint")
  void shouldReturnCreditsWhenGettingMovieCredits() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/27205/credits"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 27205,
                          "cast": [
                            {
                              "id": 6193,
                              "name": "Leonardo DiCaprio",
                              "order": 0,
                              "cast_id": 1,
                              "credit_id": "52fe4534c3a36847f80a7cd1",
                              "adult": false,
                              "gender": 2,
                              "popularity": 50.0
                            },
                            {
                              "id": 2524,
                              "name": "Tom Hardy",
                              "order": 2,
                              "cast_id": 5,
                              "credit_id": "52fe4534c3a36847f80a7cdb",
                              "adult": false,
                              "gender": 2,
                              "popularity": 40.0
                            }
                          ],
                          "crew": []
                        }
                        """)));

    var credits = service.getMovieCreditsMetadata("27205");

    assertThat(credits.getCast()).hasSize(2);
    assertThat(credits.getCast().get(0).getName()).isEqualTo("Leonardo DiCaprio");
    assertThat(credits.getCast().get(1).getName()).isEqualTo("Tom Hardy");
  }

  @Test
  @DisplayName("Should deserialize collection when response includes belongs_to_collection")
  void shouldDeserializeCollectionWhenResponseIncludesBelongsToCollection() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/movie/120"))
            .withQueryParam("append_to_response", equalTo("credits,release_dates"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "id": 120,
                          "title": "The Lord of the Rings: The Fellowship of the Ring",
                          "adult": false,
                          "release_date": "2001-12-18",
                          "popularity": 90.0,
                          "vote_count": 20000,
                          "vote_average": 8.4,
                          "video": false,
                          "belongs_to_collection": {
                            "id": 119,
                            "name": "The Lord of the Rings Collection",
                            "poster_path": "/poster.jpg",
                            "backdrop_path": "/backdrop.jpg"
                          }
                        }
                        """)));

    var movie = service.getMovieMetadata("120");

    assertThat(movie.getBelongsToCollection()).isNotNull();
    assertThat(movie.getBelongsToCollection().getId()).isEqualTo(119);
    assertThat(movie.getBelongsToCollection().getName())
        .isEqualTo("The Lord of the Rings Collection");
    assertThat(movie.getBelongsToCollection().getPosterPath()).isEqualTo("/poster.jpg");
    assertThat(movie.getBelongsToCollection().getBackdropPath()).isEqualTo("/backdrop.jpg");
  }

  @Test
  @DisplayName("Should throw TmdbApiException with status code and message when API returns error")
  void shouldThrowTmdbApiExceptionWithStatusCodeWhenApiReturnsError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(401)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "status_message": "Invalid API key: You must be granted a valid key.",
                          "success": false,
                          "status_code": 7
                        }
                        """)));

    var parserResult = VideoFileParserResult.builder().title("Anything").build();

    assertThatThrownBy(() -> service.searchForMovie(parserResult))
        .isInstanceOf(TmdbApiException.class)
        .hasMessageContaining("Invalid API key: You must be granted a valid key.")
        .satisfies(ex -> assertThat(((TmdbApiException) ex).getStatusCode()).isEqualTo(401));
  }

  @Test
  @DisplayName("Should retry and succeed when temporarily rate limited")
  void shouldRetryAndSucceedWhenTemporarilyRateLimited() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Rate Limit Recovery")
            .whenScenarioStateIs(STARTED)
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"status_message":"Your request count is over the allowed limit.","status_code":25}
                        """))
            .willSetStateTo("Recovered"));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Rate Limit Recovery")
            .whenScenarioStateIs("Recovered")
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
                              "id": 1,
                              "title": "Recovered",
                              "adult": false,
                              "popularity": 1.0,
                              "vote_count": 0,
                              "vote_average": 0,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var parserResult = VideoFileParserResult.builder().title("Test").build();

    var results = service.searchForMovie(parserResult);

    assertThat(results.getResults()).hasSize(1);
    assertThat(results.getResults().getFirst().getTitle()).isEqualTo("Recovered");
  }

  @Test
  @DisplayName("Should throw TmdbApiException when rate limit persists after max retries")
  void shouldThrowTmdbApiExceptionWhenRateLimitPersistsAfterMaxRetries() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"status_message":"Your request count is over the allowed limit.","status_code":25}
                        """)));

    var parserResult = VideoFileParserResult.builder().title("Test").build();

    assertThatThrownBy(() -> service.searchForMovie(parserResult))
        .isInstanceOf(TmdbApiException.class)
        .hasMessageContaining("Your request count is over the allowed limit.")
        .satisfies(ex -> assertThat(((TmdbApiException) ex).getStatusCode()).isEqualTo(429));
  }

  // --- TV Series methods ---

  @Test
  @DisplayName("Should return TV search results when searching with title and year")
  void shouldReturnTvSearchResultsWhenSearchingWithTitleAndYear() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/tv"))
            .withQueryParam("query", equalTo("Breaking Bad"))
            .withQueryParam("first_air_date_year", equalTo("2008"))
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
                              "overview": "A chemistry teacher.",
                              "popularity": 150.0,
                              "vote_count": 12000,
                              "vote_average": 8.9
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var parserResult = VideoFileParserResult.builder().title("Breaking Bad").year("2008").build();

    var results = service.searchForTvSeries(parserResult);

    assertThat(results.getResults()).hasSize(1);
    assertThat(results.getResults().getFirst().getName()).isEqualTo("Breaking Bad");
    assertThat(results.getResults().getFirst().getId()).isEqualTo(1396);
    assertThat(results.getTotalResults()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should search for TV series without year when year is blank")
  void shouldSearchForTvSeriesWithoutYearWhenYearIsBlank() throws Exception {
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
                              "overview": "A chemistry teacher.",
                              "popularity": 150.0,
                              "vote_count": 12000,
                              "vote_average": 8.9
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var parserResult = VideoFileParserResult.builder().title("Breaking Bad").year("").build();

    var results = service.searchForTvSeries(parserResult);

    assertThat(results.getResults()).hasSize(1);
    assertThat(results.getResults().getFirst().getName()).isEqualTo("Breaking Bad");
  }

  @Test
  @DisplayName("Should return TV series metadata with appended fields")
  void shouldReturnTvSeriesMetadataWithAppendedFields() throws Exception {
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
                          "overview": "A chemistry teacher.",
                          "tagline": "All Hail the King.",
                          "first_air_date": "2008-01-20",
                          "episode_run_time": [45, 49],
                          "genres": [
                            {"id": 18, "name": "Drama"}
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
                                "popularity": 50.0
                              }
                            ],
                            "crew": []
                          },
                          "content_ratings": {
                            "results": [
                              {"iso_3166_1": "US", "rating": "TV-MA"}
                            ]
                          },
                          "external_ids": {
                            "imdb_id": "tt0903747"
                          },
                          "production_companies": [
                            {
                              "id": 2605,
                              "name": "High Bridge Entertainment",
                              "origin_country": "US"
                            }
                          ]
                        }
                        """)));

    var series = service.getTvSeriesMetadata("1396");

    assertThat(series.getName()).isEqualTo("Breaking Bad");
    assertThat(series.getTagline()).isEqualTo("All Hail the King.");
    assertThat(series.getEpisodeRunTime()).containsExactly(45, 49);
    assertThat(series.getGenres()).hasSize(1);
    assertThat(series.getGenres().getFirst().getName()).isEqualTo("Drama");
    assertThat(series.getCredits().getCast()).hasSize(1);
    assertThat(series.getCredits().getCast().getFirst().getName()).isEqualTo("Bryan Cranston");
    assertThat(series.getContentRatings().getResults()).hasSize(1);
    assertThat(series.getContentRatings().getResults().getFirst().getRating()).isEqualTo("TV-MA");
    assertThat(series.getExternalIds().getImdbId()).isEqualTo("tt0903747");
    assertThat(series.getProductionCompanies()).hasSize(1);
    assertThat(series.getProductionCompanies().getFirst().getName())
        .isEqualTo("High Bridge Entertainment");
  }

  @Test
  @DisplayName("Should return TV season details with episodes")
  void shouldReturnTvSeasonDetailsWithEpisodes() throws Exception {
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
                          "overview": "The first season.",
                          "season_number": 1,
                          "air_date": "2008-01-20",
                          "poster_path": "/1BP4xYv9ZG4ZVHkL7ocOziBbSYH.jpg",
                          "episodes": [
                            {
                              "id": 62085,
                              "name": "Pilot",
                              "overview": "Walter White, a high school chemistry teacher.",
                              "episode_number": 1,
                              "season_number": 1,
                              "air_date": "2008-01-20",
                              "runtime": 58
                            },
                            {
                              "id": 62086,
                              "name": "Cat's in the Bag...",
                              "overview": "Walt and Jesse attempt to tie up loose ends.",
                              "episode_number": 2,
                              "season_number": 1,
                              "air_date": "2008-01-27",
                              "runtime": 48
                            }
                          ]
                        }
                        """)));

    var season = service.getTvSeasonDetails("1396", 1);

    assertThat(season.getName()).isEqualTo("Season 1");
    assertThat(season.getSeasonNumber()).isEqualTo(1);
    assertThat(season.getAirDate()).isEqualTo("2008-01-20");
    assertThat(season.getEpisodes()).hasSize(2);
    assertThat(season.getEpisodes().getFirst().getName()).isEqualTo("Pilot");
    assertThat(season.getEpisodes().getFirst().getEpisodeNumber()).isEqualTo(1);
    assertThat(season.getEpisodes().getFirst().getRuntime()).isEqualTo(58);
    assertThat(season.getEpisodes().get(1).getName()).isEqualTo("Cat's in the Bag...");
  }

  @Test
  @DisplayName("Should return image bytes when download succeeds")
  void shouldReturnImageBytesWhenDownloadSucceeds() throws Exception {
    var imageBytes = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};

    wireMock.stubFor(
        get(urlPathEqualTo("/abc123.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/jpeg")
                    .withBody(imageBytes)));

    var result = service.downloadImage("/abc123.jpg");

    assertThat(result).isEqualTo(imageBytes);
  }

  @Test
  @DisplayName(
      "Should retry the image download after the delay the host asks for when rate limited")
  void shouldRetryTheImageDownloadAfterTheDelayTheHostAsksForWhenRateLimited() throws Exception {
    var imageBytes = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};

    wireMock.stubFor(
        get(urlPathEqualTo("/rate-limited.jpg"))
            .inScenario("Image Rate Limit")
            .whenScenarioStateIs(STARTED)
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", String.valueOf(RETRY_AFTER.toSeconds()))
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"status_message":"Your request count is over the allowed limit.","status_code":25}
                        """))
            .willSetStateTo("Recovered"));

    wireMock.stubFor(
        get(urlPathEqualTo("/rate-limited.jpg"))
            .inScenario("Image Rate Limit")
            .whenScenarioStateIs("Recovered")
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/jpeg")
                    .withBody(imageBytes)));

    var result = service.downloadImage("/rate-limited.jpg");

    assertThat(result).isEqualTo(imageBytes);
    var arrivals =
        wireMock.findAll(getRequestedFor(urlPathEqualTo("/rate-limited.jpg"))).stream()
            .map(arrival -> arrival.getLoggedDate().toInstant())
            .sorted()
            .toList();
    assertThat(arrivals).hasSize(2);
    assertThat(Duration.between(arrivals.getFirst(), arrivals.getLast()))
        .as("wait between the 429 and its retry")
        .isGreaterThanOrEqualTo(RETRY_AFTER);
  }

  @Test
  @DisplayName(
      "Should download the image over HTTP/2 while metadata calls stay on HTTP/1.1 when the host offers HTTP/2")
  void shouldDownloadTheImageOverHttp2WhileMetadataCallsStayOnHttp11WhenTheHostOffersHttp2()
      throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/poster.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/jpeg")
                    .withBody(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0})));
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"page": 1, "results": [], "total_results": 0, "total_pages": 0}
                        """)));

    service.downloadImage("/poster.jpg");
    service.searchForMovie(VideoFileParserResult.builder().title("Any").build());

    assertThat(protocolsTheHostSaw("/poster.jpg")).as("image download").containsExactly("HTTP/2.0");
    assertThat(protocolsTheHostSaw("/search/movie"))
        .as("metadata call")
        .containsExactly("HTTP/1.1");
  }

  @Test
  @DisplayName("Should fail the image download when the host answers after the request timeout")
  void shouldFailTheImageDownloadWhenTheHostAnswersAfterTheRequestTimeout() {
    wireMock.stubFor(
        get(urlPathEqualTo("/slow.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/jpeg")
                    .withFixedDelay(3000)
                    .withBody(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0})));

    assertThatThrownBy(() -> service.downloadImage("/slow.jpg"))
        .isInstanceOf(HttpTimeoutException.class);
  }

  private List<String> protocolsTheHostSaw(String path) {
    return wireMock.findAll(getRequestedFor(urlPathEqualTo(path))).stream()
        .map(LoggedRequest::getProtocol)
        .toList();
  }

  @Test
  @DisplayName("Should report the status when the image endpoint returns 404")
  void shouldReportTheStatusWhenTheImageEndpointReturns404() {
    wireMock.stubFor(
        get(urlPathEqualTo("/nonexistent.jpg")).willReturn(aResponse().withStatus(404)));

    assertThatThrownBy(() -> service.downloadImage("/nonexistent.jpg"))
        .isInstanceOfSatisfying(
            ImageDownloadException.class,
            failure -> {
              assertThat(failure.getStatusCode()).isEqualTo(404);
              assertThat(failure.getRetryAfter()).isEmpty();
            });
  }

  @Test
  @DisplayName("Should report the requested delay when the image host keeps answering 429")
  void shouldReportTheRequestedDelayWhenTheImageHostKeepsAnswering429() {
    wireMock.stubFor(
        get(urlPathEqualTo("/still-limited.jpg"))
            .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "0")));

    assertThatThrownBy(() -> service.downloadImage("/still-limited.jpg"))
        .isInstanceOfSatisfying(
            ImageDownloadException.class,
            failure -> {
              assertThat(failure.getStatusCode()).isEqualTo(429);
              assertThat(failure.getRetryAfter()).contains(Duration.ZERO);
            });
  }

  @Test
  @DisplayName("Should return the image when its body is exactly the download limit")
  void shouldReturnImageWhenItsBodyIsExactlyTheDownloadLimit() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/at-limit.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Length", String.valueOf(DOWNLOAD_LIMIT_BYTES))
                    .withBody(new byte[DOWNLOAD_LIMIT_BYTES])));

    var result = service.downloadImage("/at-limit.jpg");

    assertThat(result).hasSize(DOWNLOAD_LIMIT_BYTES);
  }

  @Test
  @DisplayName(
      "Should fail the download without waiting for the body to end when it passes the download limit")
  void shouldFailDownloadWithoutWaitingForBodyToEndWhenItPassesTheDownloadLimit() throws Exception {
    var bodyEnd = new CountDownLatch(1);
    var host = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    host.createContext(
        "/endless.jpg",
        sendBytesThenHold(DOWNLOAD_LIMIT_BYTES + 1, new CountDownLatch(1), bodyEnd));
    host.start();
    try {
      var hostImageService = hostImageService(host);

      assertThatThrownBy(() ->
              BoundedTask.runWithin(
                  Duration.ofSeconds(30), () -> hostImageService.downloadImage("/endless.jpg")))
          .isInstanceOfSatisfying(
              ImageDownloadException.class,
              failure -> assertThat(failure.getStatusCode()).isEqualTo(200));
    } finally {
      bodyEnd.countDown();
      host.stop(0);
    }
  }

  @Test
  @DisplayName(
      "Should report the interrupt when the download is interrupted while reading the body")
  void shouldReportTheInterruptWhenDownloadIsInterruptedWhileReadingTheBody() throws Exception {
    var bodySent = new CountDownLatch(1);
    var bodyEnd = new CountDownLatch(1);
    var host = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    host.createContext("/stalled.jpg", sendBytesThenHold(DOWNLOAD_LIMIT_BYTES, bodySent, bodyEnd));
    host.start();
    try (var download =
        BoundedTask.start(() -> hostImageService(host).downloadImage("/stalled.jpg"))) {
      // The host's write returns only once the download has read most of the body, so the
      // download now waits inside the body for the byte past the limit.
      assertThat(bodySent.await(30, TimeUnit.SECONDS)).isTrue();

      download.interrupt();

      assertThatThrownBy(() -> download.await(Duration.ofSeconds(30)))
          .isInstanceOf(InterruptedException.class);
    } finally {
      bodyEnd.countDown();
      host.stop(0);
    }
  }

  private TheMovieDatabaseHttpService hostImageService(HttpServer host) {
    return new TheMovieDatabaseHttpService(
        "",
        wireMock.baseUrl(),
        "http://127.0.0.1:" + host.getAddress().getPort(),
        tmdbClient,
        tmdbImageClient,
        objectMapper,
        clock);
  }

  // Sends a chunked body of the given length and keeps it open until the latch opens, so a reader
  // that waits for the end of the body waits until then.
  private static HttpHandler sendBytesThenHold(
      int length, CountDownLatch bodySent, CountDownLatch bodyEnd) {
    return exchange -> {
      exchange.sendResponseHeaders(200, 0);
      exchange.getResponseBody().write(new byte[length]);
      exchange.getResponseBody().flush();
      bodySent.countDown();
      try {
        bodyEnd.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      } finally {
        exchange.close();
      }
    };
  }

  @Test
  @DisplayName(
      "Should fail the download before reading the body when the host declares more than the download limit")
  void shouldFailDownloadBeforeReadingBodyWhenHostDeclaresMoreThanTheDownloadLimit() {
    wireMock.stubFor(
        get(urlPathEqualTo("/declared-over-limit.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Length", String.valueOf(DOWNLOAD_LIMIT_BYTES + 1))
                    .withBody(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0})));

    assertThatThrownBy(() -> service.downloadImage("/declared-over-limit.jpg"))
        .isInstanceOfSatisfying(
            ImageDownloadException.class,
            failure -> assertThat(failure.getStatusCode()).isEqualTo(200));
  }

  @Test
  @DisplayName("Should report a network error when the body ends before its declared length")
  void shouldReportANetworkErrorWhenBodyEndsBeforeItsDeclaredLength() {
    wireMock.stubFor(
        get(urlPathEqualTo("/cut-short.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Length", "1000")
                    .withBody(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0})));

    assertThatThrownBy(() -> service.downloadImage("/cut-short.jpg"))
        .isInstanceOf(IOException.class)
        .isNotInstanceOf(ImageDownloadException.class);
  }

  @Test
  @DisplayName("Should exclude image from cache when downloading")
  void shouldExcludeImageFromCacheWhenDownloading() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withHeader("Cache-Control", "public, max-age=300")
                    .withBody(
                        """
                        {
                          "page": 1,
                          "results": [
                            {
                              "id": 1,
                              "title": "Cache Test",
                              "adult": false,
                              "popularity": 1.0,
                              "vote_count": 0,
                              "vote_average": 0,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    service.searchForMovie(VideoFileParserResult.builder().title("Cache Test").build());

    var cachedUris = new ArrayList<URI>();
    tmdbHttpCache.uris().forEachRemaining(cachedUris::add);
    assertThat(cachedUris).as("Metadata API response should be cached").isNotEmpty();

    var imageBytes = new byte[] {(byte) 0xFF, (byte) 0xD8};
    wireMock.stubFor(
        get(urlPathEqualTo("/cached-poster.jpg"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/jpeg")
                    .withHeader("Cache-Control", "public, max-age=300")
                    .withBody(imageBytes)));

    service.downloadImage("/cached-poster.jpg");

    cachedUris.clear();
    tmdbHttpCache.uris().forEachRemaining(cachedUris::add);
    assertThat(cachedUris)
        .as("Image download should not enter the metadata cache")
        .noneMatch(uri -> uri.getPath().contains("/cached-poster.jpg"));
  }

  @Test
  @DisplayName("Should succeed when rate limited for four consecutive attempts")
  void shouldSucceedWhenRateLimitedForFourConsecutiveAttempts() throws Exception {
    var rateLimitBody =
        """
        {"status_message":"Your request count is over the allowed limit.","status_code":25}
        """;

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Four Retries")
            .whenScenarioStateIs(STARTED)
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(rateLimitBody))
            .willSetStateTo("Retry2"));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Four Retries")
            .whenScenarioStateIs("Retry2")
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(rateLimitBody))
            .willSetStateTo("Retry3"));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Four Retries")
            .whenScenarioStateIs("Retry3")
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(rateLimitBody))
            .willSetStateTo("Retry4"));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Four Retries")
            .whenScenarioStateIs("Retry4")
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(rateLimitBody))
            .willSetStateTo("Recovered"));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .inScenario("Four Retries")
            .whenScenarioStateIs("Recovered")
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
                              "id": 1,
                              "title": "Recovered After Four",
                              "adult": false,
                              "popularity": 1.0,
                              "vote_count": 0,
                              "vote_average": 0,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var parserResult = VideoFileParserResult.builder().title("Test").build();

    var results = service.searchForMovie(parserResult);

    assertThat(results.getResults()).hasSize(1);
    assertThat(results.getResults().getFirst().getTitle()).isEqualTo("Recovered After Four");
  }

  @Test
  @DisplayName("Should complete concurrent requests when intermittently rate limited")
  void shouldCompleteConcurrentRequestsWhenIntermittentlyRateLimited() throws Exception {
    var titles = IntStream.rangeClosed(1, 20).mapToObj(caller -> "Caller " + caller).toList();
    titles.forEach(this::stubSearchRateLimitedOnce);

    var futures = new ArrayList<Future<TmdbSearchResults>>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (var title : titles) {
        var parserResult = VideoFileParserResult.builder().title(title).build();
        futures.add(executor.submit(() -> service.searchForMovie(parserResult)));
      }
    }

    var servedStatuses =
        wireMock.getAllServeEvents().stream()
            .map(event -> event.getResponse().getStatus())
            .toList();
    assertThat(Collections.frequency(servedStatuses, 429))
        .as("every caller is rate limited once before it is answered")
        .isEqualTo(titles.size());
    for (var caller = 0; caller < titles.size(); caller++) {
      assertThat(futures.get(caller).get().getResults())
          .extracting(TmdbSearchResult::getTitle)
          .containsExactly(titles.get(caller));
    }
  }

  // A scenario per title rate limits every concurrent caller exactly once, whatever the order in
  // which their requests arrive.
  private void stubSearchRateLimitedOnce(String title) {
    var scenario = "Rate limited " + title;
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo(title))
            .inScenario(scenario)
            .whenScenarioStateIs(STARTED)
            .willReturn(
                aResponse()
                    .withStatus(429)
                    .withHeader("Retry-After", "0")
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"status_message":"Your request count is over the allowed limit.","status_code":25}
                        """))
            .willSetStateTo("Recovered"));

    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo(title))
            .inScenario(scenario)
            .whenScenarioStateIs("Recovered")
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
                              "id": 1,
                              "title": "%s",
                              "adult": false,
                              "popularity": 1.0,
                              "vote_count": 0,
                              "vote_average": 0,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """
                            .formatted(title))));
  }

  @Test
  @DisplayName("Should complete concurrent search requests without errors")
  void shouldCompleteConcurrentSearchRequestsWithoutErrors() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withFixedDelay(100)
                    .withBody(
                        """
                        {
                          "page": 1,
                          "results": [
                            {
                              "id": 1,
                              "title": "Test",
                              "adult": false,
                              "popularity": 1.0,
                              "vote_count": 0,
                              "vote_average": 0,
                              "video": false
                            }
                          ],
                          "total_results": 1,
                          "total_pages": 1
                        }
                        """)));

    var futures = new ArrayList<Future<TmdbSearchResults>>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 20; i++) {
        futures.add(
            executor.submit(() -> {
              var parserResult = VideoFileParserResult.builder().title("Test").year("2020").build();
              return service.searchForMovie(parserResult);
            }));
      }
    }

    for (var future : futures) {
      assertThat(future.get().getResults()).hasSize(1);
    }
  }

  @Test
  @DisplayName("Should throw when request exceeds timeout")
  void shouldThrowWhenRequestExceedsTimeout() {
    wireMock.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withFixedDelay(3000)
                    .withBody(
                        """
                        {
                          "page": 1,
                          "results": [],
                          "total_results": 0,
                          "total_pages": 0
                        }
                        """)));

    assertThatThrownBy(
            () -> service.searchForMovie(VideoFileParserResult.builder().title("Slow").build()))
        .isInstanceOf(HttpTimeoutException.class);
  }
}
