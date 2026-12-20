package com.streamarr.server.compose;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;

/** Answers the two TMDB requests with which the server matches each movie: a search and details. */
final class FakeTmdb implements AutoCloseable {

  private record Movie(int id, String title, String releaseDate) {}

  private final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());

  static FakeTmdb start() {
    var tmdb = new FakeTmdb();
    tmdb.server.start();
    tmdb.match(new Movie(10378, "Big Buck Bunny", "2008-05-30"));
    tmdb.match(new Movie(45745, "Sintel", "2010-09-27"));
    tmdb.match(new Movie(9761, "Elephants Dream", "2006-03-24"));
    return tmdb;
  }

  private void match(Movie movie) {
    server.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .withQueryParam("query", equalTo(movie.title()))
            .willReturn(
                json(
                    """
                    {"page": 1, "results": [{"id": %d, "title": "%s", "original_title": "%s",
                      "release_date": "%s", "popularity": 10.0, "vote_count": 100,
                      "vote_average": 6.0}],
                     "total_results": 1, "total_pages": 1}
                    """
                        .formatted(
                            movie.id(), movie.title(), movie.title(), movie.releaseDate()))));
    server.stubFor(
        get(urlPathEqualTo("/movie/" + movie.id()))
            .willReturn(
                json(
                    """
                    {"id": %d, "title": "%s", "original_title": "%s", "release_date": "%s",
                     "overview": "A short film.", "runtime": 10, "genres": [],
                     "production_companies": [], "credits": {"id": %d, "cast": [], "crew": []},
                     "release_dates": {"results": []}}
                    """
                        .formatted(
                            movie.id(),
                            movie.title(),
                            movie.title(),
                            movie.releaseDate(),
                            movie.id()))));
  }

  private static ResponseDefinitionBuilder json(String body) {
    return aResponse().withHeader("Content-Type", "application/json").withBody(body);
  }

  int port() {
    return server.port();
  }

  @Override
  public void close() {
    server.stop();
  }
}
