package com.streamarr.server.compose;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;

/** Answers the two TMDB requests with which the server matches one movie: a search and details. */
final class FakeTmdb implements AutoCloseable {

  private static final String JSON = "application/json";

  private final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());

  static FakeTmdb start() {
    var tmdb = new FakeTmdb();
    tmdb.server.start();
    tmdb.server.stubFor(
        get(urlPathEqualTo("/search/movie"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", JSON)
                    .withBody(
                        """
                        {"page": 1, "results": [{"id": 10378, "title": "Big Buck Bunny",
                          "original_title": "Big Buck Bunny", "release_date": "2008-05-30",
                          "popularity": 10.0, "vote_count": 100, "vote_average": 6.0}],
                         "total_results": 1, "total_pages": 1}
                        """)));
    tmdb.server.stubFor(
        get(urlPathEqualTo("/movie/10378"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", JSON)
                    .withBody(
                        """
                        {"id": 10378, "title": "Big Buck Bunny", "original_title": "Big Buck Bunny",
                         "release_date": "2008-05-30", "overview": "A giant rabbit takes revenge.",
                         "runtime": 10, "genres": [], "production_companies": [],
                         "credits": {"id": 10378, "cast": [], "crew": []},
                         "release_dates": {"results": []}}
                        """)));
    return tmdb;
  }

  int port() {
    return server.port();
  }

  @Override
  public void close() {
    server.stop();
  }
}
