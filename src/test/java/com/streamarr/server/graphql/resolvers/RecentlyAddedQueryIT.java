package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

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
  @DisplayName("Should return Recently added media and a scoped edge when a Profile queries movies")
  void shouldReturnRecentlyAddedMediaAndAScopedEdgeWhenAProfileQueriesMovies() {
    var identity = auth.createIdentity();
    var otherViewer = auth.createIdentity();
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
      assertThat(edge.at("/node/__typename").asString()).isEqualTo("RecentlyAddedMedia");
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
      var foreign =
          http.execute(
              auth.profileBearer(otherViewer),
              query.formatted(library.getId(), edge.path("cursor")));
      assertThat(foreign.at("/errors/0/extensions/code").asString()).isEqualTo("INVALID_CURSOR");
      assertThat(foreign.at("/data/library/recentlyAdded").isNull()).isTrue();
    } finally {
      auth.deleteIdentity(otherViewer);
      auth.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName("Should expose all arrival dates when a series has one playable episode")
  void shouldExposeAllArrivalDatesWhenASeriesHasOnePlayableEpisode() {
    var identity = auth.createIdentity();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var time = Instant.parse("2020-06-01T12:00:00Z");
    var show = newSeries(library, "Night", time);
    var episode = playableEpisode(newSeason(show, 1), 1, time);
    addVersion(episode);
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
      var media = result.at("/data/library/recentlyAdded/edges/0/node");
      assertThat(media.path("id").asString()).isEqualTo(show.getId().toString());
      assertThat(media.path("episodeCount").asInt()).isOne();
      assertThat(media.at("/target/id").asString()).isEqualTo(episode.getId().toString());
      for (var parent : List.of("", "/target", "/target/season", "/target/season/series")) {
        assertThat(media.at(parent + "/addedAt").asString()).as(parent).isEqualTo(time.toString());
      }
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName("Should refuse Recently added when no Profile is selected")
  void shouldRefuseRecentlyAddedWhenNoProfileIsSelected() {
    var identity = auth.createIdentity();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var result = http.execute(auth.accountBearer(identity), shelfQuery(library.getId()));

      assertThat(result.at("/errors/0/extensions/code").asString()).isEqualTo("PROFILE_REQUIRED");
      assertThat(result.at("/data/library/recentlyAdded").isMissingNode()).isTrue();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  private String shelfQuery(UUID libraryId) {
    return """
    {library(id:"%s"){ recentlyAdded(first:1) {edges { node {id}}} }}
    """
        .formatted(libraryId);
  }

  @Test
  @DisplayName("Should page Season and Series targets by title and ID when arrival times tie")
  void shouldPageSeasonAndSeriesTargetsByTitleAndIdWhenArrivalTimesTie() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var time = Instant.parse("2020-06-01T12:00:00Z");
    var last = newSeries(library, "Zulu", time);
    playableEpisode(newSeason(last, 1), 1, time);
    playableEpisode(newSeason(last, 2), 1, time);
    var tied = new ArrayList<Season>();
    for (var title : List.of("apple", "Apple")) {
      var season = newSeason(newSeries(library, title, time), 1);
      playableEpisode(season, 1, time.minus(Duration.ofDays(1)).minusSeconds(1));
      playableEpisode(season, 2, time.minus(Duration.ofDays(1)));
      playableEpisode(season, 3, time);
      tied.add(season);
    }

    tied.sort(Comparator.comparing(season -> season.getSeries().getId().toString()));
    var expected = List.of(tied.getFirst(), tied.getLast(), last);
    var identity = auth.createIdentity();
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var bearer = auth.profileBearer(identity);
      var query =
          """
          { library(id:"%s") { recentlyAdded(first:1, after:%s) {
            edges { cursor orderKey node { id episodeCount target {
              __typename ... on Season {id} ... on Series {id}
            } } }
            pageInfo { hasNextPage }
          } } }
          """;
      var after = "null";
      var keys = new ArrayList<String>();
      for (var target : expected) {
        var result = http.execute(bearer, query.formatted(library.getId(), after));
        assertThat(result.has("errors")).as(result.toPrettyString()).isFalse();
        var page = result.at("/data/library/recentlyAdded");
        assertThat(page.path("edges")).hasSize(1);
        var edge = page.at("/edges/0");
        var show = target instanceof Season season ? season.getSeries() : last;
        assertThat(edge.at("/node/id").asString()).isEqualTo(show.getId().toString());
        assertThat(edge.at("/node/episodeCount").asInt()).isEqualTo(2);
        assertThat(edge.at("/node/target/__typename").asString())
            .isEqualTo(target instanceof Season ? "Season" : "Series");
        assertThat(edge.at("/node/target/id").asString()).isEqualTo(target.getId().toString());
        assertThat(page.at("/pageInfo/hasNextPage").asBoolean())
            .isEqualTo(!target.equals(expected.getLast()));
        keys.add(edge.path("orderKey").asString());
        after = edge.path("cursor").toString();
      }

      assertThat(keys).isSorted().doesNotHaveDuplicates();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  private Series newSeries(Library library, String title, Instant added) {
    return series.saveAndFlush(
        Series.builder().library(library).title(title).titleSort(title).addedAt(added).build());
  }

  private Season newSeason(Series show, int number) {
    return seasons.saveAndFlush(
        Season.builder()
            .library(show.getLibrary())
            .series(show)
            .seasonNumber(number)
            .addedAt(show.getAddedAt())
            .build());
  }

  private Episode playableEpisode(Season season, int number, Instant added) {
    var episode =
        episodes.saveAndFlush(
            Episode.builder()
                .season(season)
                .library(season.getLibrary())
                .episodeNumber(number)
                .addedAt(added)
                .build());
    addVersion(episode);
    return episode;
  }

  private void addVersion(Episode episode) {
    files.saveAndFlush(
        MediaFile.builder()
            .libraryId(episode.getLibrary().getId())
            .mediaId(episode.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("episode.mkv")
            .filepathUri("file:///library/" + UUID.randomUUID() + "/episode.mkv")
            .build());
  }

  @Test
  @DisplayName("Should refuse Recently added when the Profile token has expired")
  void shouldRefuseRecentlyAddedWhenTheProfileTokenHasExpired() {
    var identity = auth.createIdentity();
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var result = http.execute(auth.expiredProfileBearer(identity), shelfQuery(library.getId()));

      assertThat(result.path("code").asString()).isEqualTo("EXPIRED_TOKEN");
      assertThat(result.has("data")).isFalse();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName("Should count each series' own day when one page spans a week")
  void shouldCountEachSeriesOwnDayWhenOnePageSpansAWeek() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var monday = Instant.parse("2020-06-01T12:00:00Z");
    var nextMonday = monday.plus(Duration.ofDays(7));
    var earlier = newSeason(newSeries(library, "Earlier", monday), 1);
    var later = newSeason(newSeries(library, "Later", nextMonday), 1);
    playableEpisode(earlier, 1, monday.minus(Duration.ofDays(2)));
    var first = playableEpisode(earlier, 2, monday);
    playableEpisode(later, 1, monday);
    var second = playableEpisode(later, 2, nextMonday);

    var edges = shelfEdges(library);

    assertThat(edges.valueStream().map(edge -> edge.at("/node/target/id").asString()))
        .containsExactly(second.getId().toString(), first.getId().toString());
    assertThat(edges.valueStream().map(edge -> edge.at("/node/episodeCount").asInt()))
        .containsExactly(1, 1);
  }

  private JsonNode shelfEdges(Library library) {
    var identity = auth.createIdentity();
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var result =
          http.execute(
              auth.profileBearer(identity),
              """
              { library(id:"%s") { recentlyAdded(first:2) {
                edges { node { episodeCount target {
                  ... on Episode { id } ... on Season { id } ... on Series { id }
                } } }
              } } }
              """
                  .formatted(library.getId()));
      assertThat(result.has("errors")).as(result.toPrettyString()).isFalse();
      return result.at("/data/library/recentlyAdded/edges");
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName("Should target the only playable episode when its neighbor lost its last file")
  void shouldTargetTheOnlyPlayableEpisodeWhenItsNeighborLostItsLastFile() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var time = Instant.parse("2020-06-01T12:00:00Z");
    var season = newSeason(newSeries(library, "Night", time), 1);
    var playable = playableEpisode(season, 1, time);
    episodes.saveAndFlush(
        Episode.builder()
            .library(library)
            .season(season)
            .episodeNumber(2)
            .addedAt(time.minusSeconds(60))
            .lostFilesAt(time.plusSeconds(60))
            .build());

    var edges = shelfEdges(library);

    assertThat(edges.size()).isOne();
    assertThat(edges.at("/0/node/episodeCount").asInt()).isOne();
    assertThat(edges.at("/0/node/target/id").asString()).isEqualTo(playable.getId().toString());
  }
}
