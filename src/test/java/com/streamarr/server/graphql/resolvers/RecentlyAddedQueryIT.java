package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("IntegrationTest")
@DisplayName("Recently Added Query Tests")
class RecentlyAddedQueryIT extends AbstractIntegrationTest {
  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private SeriesRepository series;
  @Autowired private MediaFileRepository files;
  @Autowired private SeasonRepository seasons;
  @Autowired private EpisodeRepository episodes;

  @LocalServerPort private int port;

  @Test
  @DisplayName(
      "Should deliver comparable keys and reusable cursors when Added dates tie or are missing")
  void shouldDeliverComparableKeysAndReusableCursorsWhenAddedDatesTieOrAreMissing() {
    var identity = auth.createIdentity();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var time = Instant.parse("2018-02-03T00:00:00Z");
    for (var title : List.of("Zulu", "Alpha", "Beta", "Absent")) {
      series.saveAndFlush(
          Series.builder()
              .library(library)
              .title(title)
              .titleSort(title)
              .addedAt(title.equals("Absent") ? null : time)
              .build());
    }

    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var query =
          """
          {library(id:"%s"){items(first:4,after:%s,sort:{by:ADDED,direction:DESC}){
            edges {cursor orderKey node {... on Series {title}}}
          }}}
          """;
      var bearer = auth.profileBearer(identity);
      var result = http.execute(bearer, query.formatted(library.getId(), "null"));
      assertThat(result.has("errors")).as(result.toPrettyString()).isFalse();
      var edges = result.at("/data/library/items/edges");
      assertThat(edges)
          .extracting(edge -> edge.at("/node/title").asString())
          .containsExactly("Alpha", "Beta", "Zulu", "Absent");
      assertThat(edges)
          .extracting(edge -> edge.path("orderKey").asString())
          .isSorted()
          .doesNotHaveDuplicates();
      var after = http.execute(bearer, query.formatted(library.getId(), edges.at("/0/cursor")));
      assertThat(after.at("/data/library/items/edges"))
          .extracting(edge -> edge.at("/node/title").asString())
          .containsExactly("Beta", "Zulu", "Absent");
      var end = http.execute(bearer, query.formatted(library.getId(), edges.at("/3/cursor")));
      assertThat(end.has("errors")).as(end.toPrettyString()).isFalse();
      assertThat(end.at("/data/library/items/edges")).isEmpty();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName("Should return a movie card and a scoped edge when a Profile reads Recently added")
  void shouldReturnAMovieCardAndAScopedEdgeWhenAProfileReadsRecentlyAdded() {
    var identity = auth.createIdentity();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var time = Instant.parse("2019-02-03T00:00:00Z");
    var movie =
        movies.saveAndFlush(
            Movie.builder().library(library).title("Dawn").titleSort("Dawn").addedAt(time).build());
    movies.saveAndFlush(
        Movie.builder()
            .library(library)
            .title("Absent")
            .titleSort("Absent")
            .addedAt(time.plusSeconds(1))
            .build());
    files.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .mediaId(movie.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("movie.mkv")
            .filepathUri("file:///library/" + UUID.randomUUID() + "/movie.mkv")
            .build());
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var query =
          """
          { library(id:"%s") { recentlyAdded(first:1, after:%s) {
            edges { cursor orderKey node { __typename id addedAt episodeCount target { ... on Movie {id addedAt} } } }
            pageInfo { hasNextPage }
          } } }
          """;
      var bearer = auth.profileBearer(identity);
      var result = http.execute(bearer, query.formatted(library.getId(), "null"));
      assertThat(result.has("errors")).as(result.toPrettyString()).isFalse();
      var edge = result.at("/data/library/recentlyAdded/edges/0");
      assertThat(edge.at("/node/__typename").asString()).isEqualTo("RecentlyAddedCard");
      assertThat(edge.at("/node/id").asString()).isEqualTo(movie.getId().toString());
      assertThat(edge.at("/node/addedAt").asString()).isEqualTo(time.toString());
      assertThat(edge.at("/node/target/addedAt").asString()).isEqualTo(time.toString());
      assertThat(edge.at("/node/target/id").asString()).isEqualTo(movie.getId().toString());
      assertThat(edge.at("/node/episodeCount").isNull()).isTrue();
      assertThat(edge.path("orderKey").asString()).isNotBlank();
      assertThat(result.at("/data/library/recentlyAdded/pageInfo/hasNextPage").asBoolean())
          .isFalse();
      var other = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
      var rejected = http.execute(bearer, query.formatted(other.getId(), edge.path("cursor")));
      assertThat(rejected.at("/errors/0/extensions/code").asString()).isEqualTo("INVALID_CURSOR");
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName("Should expose all arrival dates when a series has one playable episode")
  void shouldExposeAllArrivalDatesWhenASeriesHasOnePlayableEpisode() {
    var identity = auth.createIdentity();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var time = Instant.parse("2020-06-01T12:00:00Z");
    var show =
        series.saveAndFlush(Series.builder().library(library).title("Night").addedAt(time).build());
    var season =
        seasons.saveAndFlush(
            Season.builder().library(library).series(show).seasonNumber(1).addedAt(time).build());
    var episode =
        episodes.saveAndFlush(
            Episode.builder()
                .season(season)
                .library(library)
                .episodeNumber(1)
                .addedAt(time)
                .build());
    files.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .mediaId(episode.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("episode.mkv")
            .filepathUri("file:///library/" + UUID.randomUUID() + "/episode.mkv")
            .build());
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var result =
          http.execute(
              auth.profileBearer(identity),
              """
              { library(id:"%s") { recentlyAdded(first:2) {
                edges { node { id addedAt episodeCount target { ... on Episode {id addedAt season {addedAt series {addedAt}}} } } }
              } } }
              """
                  .formatted(library.getId()));
      assertThat(result.has("errors")).as(result.toPrettyString()).isFalse();
      var card = result.at("/data/library/recentlyAdded/edges/0/node");
      assertThat(card.path("id").asString()).isEqualTo(show.getId().toString());
      assertThat(card.path("episodeCount").asInt()).isOne();
      assertThat(card.at("/target/id").asString()).isEqualTo(episode.getId().toString());
      for (var parent : List.of("", "/target", "/target/season", "/target/season/series")) {
        assertThat(card.at(parent + "/addedAt").asString()).as(parent).isEqualTo(time.toString());
      }
    } finally {
      auth.deleteIdentity(identity);
    }
  }
}
