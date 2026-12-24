package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.streaming.WatchHistoryRepository;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("IntegrationTest")
@DisplayName("Library Item Placement Tests")
class LibraryItemPlacementIT extends AbstractIntegrationTest {
  @LocalServerPort private int port;
  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasons;
  @Autowired private EpisodeRepository episodes;
  @Autowired private MovieService movieService;
  @Autowired private ArtworkRequestService artwork;
  @Autowired private MeterRegistry metrics;
  @Autowired private WatchHistoryRepository history;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactions;

  private static final Instant WHOLE_MINUTE = Instant.parse("2026-10-19T15:07:00Z");

  @ParameterizedTest
  @CsvSource({
    "MOVIE,TITLE,ASC", "MOVIE,TITLE,DESC",
    "MOVIE,ADDED,ASC", "MOVIE,ADDED,DESC",
    "MOVIE,RELEASE_DATE,ASC", "MOVIE,RELEASE_DATE,DESC",
    "MOVIE,RUNTIME,ASC", "MOVIE,RUNTIME,DESC",
    "MOVIE,LAST_WATCHED,ASC", "MOVIE,LAST_WATCHED,DESC",
    "SERIES,TITLE,ASC", "SERIES,TITLE,DESC",
    "SERIES,ADDED,ASC", "SERIES,ADDED,DESC",
    "SERIES,RELEASE_DATE,ASC", "SERIES,RELEASE_DATE,DESC",
    "SERIES,RUNTIME,ASC", "SERIES,RUNTIME,DESC",
    "SERIES,LAST_WATCHED,ASC", "SERIES,LAST_WATCHED,DESC"
  })
  @DisplayName(
      "Should supply identical query and event edges when sorting by any field, including"
          + " mixed-case titles and whole-minute timestamps")
  void shouldSupplyIdenticalQueryAndEventEdgesWhenSortingByAnyField(
      MediaType kind, OrderMediaBy by, SortDirection direction) {
    var identity = auth.createIdentity();
    var bearer = auth.profileBearer(identity);
    var change = timestampItem(kind, identity.profile().getId());
    var arguments =
        "sort: {by: %s, direction: %s}, filter: {unmatched: true}".formatted(by, direction);
    try (var http =
            new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
        var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer)) {
      var query =
          http.execute(
              bearer,
              """
              { library(id: "%s") { items(first: 10, %s) {
                edges { cursor orderKey node { ... on Movie { id } ... on Series { id } } }
              } } }
              """
                  .formatted(change.libraryId(), arguments));
      assertThat(query.has("errors")).as(query.toPrettyString()).isFalse();
      assertThat(query.at("/data/library/items/edges").size()).isEqualTo(1);
      assertThat(liveEdge(socket, change, arguments))
          .isEqualTo(query.at("/data/library/items/edges/0"));
    } finally {
      new ActiveSubscriptions(metrics).awaitNoneActive();
      auth.deleteIdentity(identity);
    }
  }

  private JsonNode liveEdge(
      GraphQlTransportWsTestClient socket, LibraryItemUpdatedEvent change, String arguments) {
    socket.subscribe(
        "minute",
        """
        subscription { libraryItemUpdated(libraryId: "%s") {
          itemId placement(%s) { ... on MediaEdge { cursor orderKey node { ... on Movie { id } ... on Series { id } } } }
        } }
        """
            .formatted(change.libraryId(), arguments));
    new ActiveSubscriptions(metrics).awaitCount("libraryItemUpdated", 1);
    transactions.executeWithoutResult(_ -> events.publishEvent(change));
    var message = socket.nextMessageFor("minute");
    assertThat(message.at("/payload").has("errors")).as(message.toPrettyString()).isFalse();
    assertThat(message.at("/payload/data/libraryItemUpdated/itemId").asString())
        .isEqualTo(change.itemId().toString());
    assertThat(message.at("/payload/data/libraryItemUpdated/placement/node/id").asString())
        .isEqualTo(change.itemId().toString());
    return message.at("/payload/data/libraryItemUpdated/placement");
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName("Should page by title around the live edge when added times tie")
  void shouldPageByTitleAroundTheLiveEdgeWhenAddedTimesTie(MediaType kind) {
    var identity = auth.createIdentity();
    try {
      var change = timestampItem(kind, identity.profile().getId());
      var library = libraries.findById(change.libraryId()).orElseThrow();
      var first = saveTitledItem(library, kind, "Alpha");
      var last = saveTitledItem(library, kind, "Zulu");

      var edges = pageAroundLiveEdge(auth.profileBearer(identity), change, OrderMediaBy.ADDED);

      assertThat(edges)
          .extracting(edge -> edge.at("/node/id").asString())
          .containsExactly(
              first.getId().toString(), change.itemId().toString(), last.getId().toString());
      assertThat(edges)
          .extracting(edge -> edge.path("orderKey").asString())
          .isSorted()
          .doesNotHaveDuplicates();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName(
      "Should page from newer watches to unwatched items when using the last-watched live edge")
  void shouldPageFromNewerWatchesToUnwatchedItemsWhenUsingTheLastWatchedLiveEdge(MediaType kind) {
    var identity = auth.createIdentity();
    try {
      var profile = identity.profile().getId();
      var change = timestampItem(kind, profile);
      var library = libraries.findById(change.libraryId()).orElseThrow();
      var newer = saveTitledItem(library, kind, "Zulu");
      watchAt(newer, profile, WHOLE_MINUTE.plusSeconds(1));
      var unwatched = saveTitledItem(library, kind, "Alpha");

      var edges =
          pageAroundLiveEdge(auth.profileBearer(identity), change, OrderMediaBy.LAST_WATCHED);

      assertThat(edges)
          .extracting(edge -> edge.at("/node/id").asString())
          .containsExactly(
              newer.getId().toString(), change.itemId().toString(), unwatched.getId().toString());
      assertThat(edges)
          .extracting(edge -> edge.path("orderKey").asString())
          .isSorted()
          .doesNotHaveDuplicates();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  private List<JsonNode> pageAroundLiveEdge(
      String bearer, LibraryItemUpdatedEvent change, OrderMediaBy by) {
    var arguments = "sort: {by: %s, direction: DESC}, filter: {unmatched: true}".formatted(by);
    try (var http =
            new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
        var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer)) {
      var edge = liveEdge(socket, change, arguments);
      var cursor = edge.path("cursor");
      var pages =
          http.execute(
              bearer,
              """
              { library(id: "%1$s") {
                previous: items(last: 1, before: %2$s, %3$s) {
                  edges { orderKey node { ... on Movie { id } ... on Series { id } } }
                }
                next: items(first: 1, after: %2$s, %3$s) {
                  edges { orderKey node { ... on Movie { id } ... on Series { id } } }
                }
              } }
              """
                  .formatted(change.libraryId(), cursor, arguments));
      assertThat(pages.has("errors")).as(pages.toPrettyString()).isFalse();
      return List.of(
          pages.at("/data/library/previous/edges/0"), edge, pages.at("/data/library/next/edges/0"));
    } finally {
      new ActiveSubscriptions(metrics).awaitNoneActive();
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName(
      "Should place a lettered title above a descending HASH landing page when its change arrives")
  void shouldPlaceLetteredTitleAboveDescendingHashLandingPageWhenItsChangeArrives(MediaType kind) {
    var library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder().type(kind).build());
    var tilde = saveTitledItem(library, kind, "~Tilde");
    var lettered = saveTitledItem(library, kind, "Zulu");
    var numbered = saveTitledItem(library, kind, "123 Numbers");
    var arguments = "sort: {by: TITLE, direction: DESC}, filter: {startLetter: HASH}";
    var identity = auth.createIdentity();
    var bearer = auth.profileBearer(identity);
    try (var http =
            new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
        var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer)) {
      var query =
          """
          { library(id: "%s") { items(%%s, %s) {
            edges { cursor orderKey node { ... on Movie { id } ... on Series { id } } }
            pageInfo { startCursor hasPreviousPage }
          } } }
          """
              .formatted(library.getId(), arguments);
      var landing = http.execute(bearer, query.formatted("first: 10"));
      assertThat(landing.has("errors")).as(landing.toPrettyString()).isFalse();
      assertThat(nodeIds(landing.at("/data/library/items/edges")))
          .containsExactly(numbered.getId().toString());
      assertThat(landing.at("/data/library/items/pageInfo/hasPreviousPage").asBoolean()).isTrue();
      socket.subscribe(
          "hash",
          """
          subscription { libraryItemUpdated(libraryId: "%s") {
            placement(%s) { ... on MediaEdge { cursor orderKey node { ... on Movie { id } ... on Series { id } } } }
          } }
          """
              .formatted(library.getId(), arguments));
      new ActiveSubscriptions(metrics).awaitCount("libraryItemUpdated", 1);
      transactions.executeWithoutResult(_ ->
          events.publishEvent(
              LibraryItemUpdatedEvent.builder()
                  .audience(LibraryItemAudience.everyProfile())
                  .libraryId(library.getId())
                  .itemId(lettered.getId())
                  .kind(kind)
                  .build()));

      var message = socket.nextMessageFor("hash");
      assertThat(message.at("/payload").has("errors")).as(message.toPrettyString()).isFalse();
      var edge = message.at("/payload/data/libraryItemUpdated/placement");
      assertThat(edge.path("orderKey").asString())
          .isLessThan(landing.at("/data/library/items/edges/0/orderKey").asString());
      var above =
          http.execute(
              bearer,
              query.formatted(
                  "last: 10, before: \"%s\""
                      .formatted(
                          landing.at("/data/library/items/pageInfo/startCursor").asString())));
      assertThat(above.has("errors")).as(above.toPrettyString()).isFalse();
      assertThat(nodeIds(above.at("/data/library/items/edges")))
          .containsExactly(tilde.getId().toString(), lettered.getId().toString());
      assertThat(above.at("/data/library/items/edges/1")).isEqualTo(edge);
    } finally {
      new ActiveSubscriptions(metrics).awaitNoneActive();
      auth.deleteIdentity(identity);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName("Should land a descending HASH jump at the top when every HASH title sorts above z")
  void shouldLandDescendingHashJumpAtTopWhenEveryHashTitleSortsAboveZ(MediaType kind) {
    var library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder().type(kind).build());
    var omega = saveTitledItem(library, kind, "Ωmega");
    var lettered = saveTitledItem(library, kind, "Alpha");
    var identity = auth.createIdentity();
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      var landing =
          http.execute(
              auth.profileBearer(identity),
              """
              { library(id: "%s") { items(first: 10, sort: {by: TITLE, direction: DESC},
                  filter: {startLetter: HASH}) {
                edges { node { ... on Movie { id } ... on Series { id } } }
                pageInfo { hasPreviousPage }
              } } }
              """
                  .formatted(library.getId()));

      assertThat(landing.has("errors")).as(landing.toPrettyString()).isFalse();
      assertThat(nodeIds(landing.at("/data/library/items/edges")))
          .containsExactly(omega.getId().toString(), lettered.getId().toString());
      assertThat(landing.at("/data/library/items/pageInfo/hasPreviousPage").asBoolean()).isFalse();
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  private BaseCollectable<?> saveTitledItem(Library library, MediaType kind, String title) {
    return switch (kind) {
      case MOVIE ->
          movies.saveAndFlush(
              Movie.builder()
                  .title(title)
                  .titleSort(title)
                  .library(library)
                  .addedAt(WHOLE_MINUTE)
                  .build());
      case SERIES ->
          seriesRepository.saveAndFlush(
              Series.builder()
                  .title(title)
                  .titleSort(title)
                  .library(library)
                  .addedAt(WHOLE_MINUTE)
                  .build());
      default -> throw new IllegalArgumentException("Expected a Library item");
    };
  }

  private List<String> nodeIds(JsonNode edges) {
    return edges.valueStream().map(edge -> edge.at("/node/id").asString()).toList();
  }

  private LibraryItemUpdatedEvent timestampItem(MediaType kind, UUID profileId) {
    var library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder().type(kind).build());
    var item = saveTitledItem(library, kind, "Whole minute");
    watchAt(item, profileId, WHOLE_MINUTE);
    return LibraryItemUpdatedEvent.builder()
        .audience(LibraryItemAudience.everyProfile())
        .libraryId(library.getId())
        .itemId(item.getId())
        .kind(kind)
        .build();
  }

  private void watchAt(BaseCollectable<?> item, UUID profileId, Instant watchedAt) {
    var library = item.getLibrary();
    var watchedId =
        switch (item) {
          case Movie movie -> movie.getId();
          case Series series ->
              episodes
                  .saveAndFlush(
                      Episode.builder()
                          .title("Episode")
                          .episodeNumber(1)
                          .library(library)
                          .files(
                              Set.of(
                                  MediaFile.builder()
                                      .libraryId(library.getId())
                                      .status(MediaFileStatus.MATCHED)
                                      .filename("episode.mkv")
                                      .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                                      .build()))
                          .season(
                              seasons.saveAndFlush(
                                  Season.builder()
                                      .seasonNumber(1)
                                      .series(series)
                                      .library(library)
                                      .build()))
                          .build())
                  .getId();
          default -> throw new IllegalArgumentException("Expected a Library item");
        };
    history.saveAndFlush(
        WatchHistory.builder()
            .profileId(profileId)
            .collectableId(watchedId)
            .watchedAt(watchedAt)
            .build());
  }

  @Test
  @DisplayName(
      "Should share query edges and retain an item excluded from another view when a title changes")
  void shouldShareQueryEdgesAndRetainAnExcludedItemWhenATitleChanges() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    movies.saveAndFlush(Movie.builder().title("Alpha").titleSort("Alpha").library(library).build());
    var changed =
        movies.saveAndFlush(
            Movie.builder().title("Charlie").titleSort("Charlie").library(library).build());
    var last =
        movies.saveAndFlush(
            Movie.builder().title("Delta").titleSort("Delta").library(library).build());
    var identity = auth.createIdentity();
    var bearer = auth.profileBearer(identity);
    try (var http =
            new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
        var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer)) {
      var before =
          http.execute(
              bearer,
              """
              { library(id: "%s") { items(first: 1, sort: {by: TITLE, direction: ASC}, filter: {unmatched: true}) {
                edges { cursor orderKey node { ... on Movie { id } } }
              } } }
              """
                  .formatted(library.getId()));
      assertThat(before.has("errors")).as(before.toPrettyString()).isFalse();
      var firstKey = before.at("/data/library/items/edges/0/orderKey").asString();
      socket.subscribe(
          "placement",
          """
          subscription { libraryItemUpdated(libraryId: "%s") {
            itemId item { ... on Movie { title } }
            placement(sort: {by: TITLE, direction: ASC}, filter: {unmatched: true}) {
              ... on MediaEdge { cursor orderKey node { ... on Movie { id title } } }
            }
            excluded: placement(filter: {years: [1900]}) { __typename ... on RemovedFromList { nodeId } }
          } }
          """
              .formatted(library.getId()));
      new ActiveSubscriptions(metrics).awaitCount("libraryItemUpdated", 1);
      try (var run = artwork.openRun("Placement test", ImageRefreshMode.PRESERVE)) {
        movieService.refreshMovieMetadata(
            changed,
            MetadataFixture.<Movie>metadataResultBuilder()
                .entity(Movie.builder().title("Bravo").titleSort("Bravo").build())
                .build(),
            run);
      }

      var message = socket.nextMessageFor("placement");
      assertThat(message.path("payload").has("errors")).as(message.toPrettyString()).isFalse();
      var update = message.at("/payload/data/libraryItemUpdated");
      var edge = update.path("placement");
      assertThat(edge.at("/node/id").asString()).isEqualTo(changed.getId().toString());
      assertThat(edge.at("/node/title").asString()).isEqualTo("Bravo");
      assertThat(update.at("/item/title").asString()).isEqualTo("Bravo");
      assertThat(edge.path("orderKey").asString()).isGreaterThan(firstKey);
      assertThat(update.at("/excluded/__typename").asString()).isEqualTo("RemovedFromList");
      assertThat(update.at("/excluded/nodeId").asString()).isEqualTo(changed.getId().toString());
      var after =
          http.execute(
              bearer,
              """
              { library(id: "%s") { items(first: 1, after: "%s", sort: {by: TITLE, direction: ASC}, filter: {unmatched: true}) {
                edges { cursor orderKey node { ... on Movie { id } } }
              } } }
              """
                  .formatted(library.getId(), edge.path("cursor").asString()));
      assertThat(after.has("errors")).as(after.toPrettyString()).isFalse();
      assertThat(after.at("/data/library/items/edges/0/node/id").asString())
          .isEqualTo(last.getId().toString());
      assertThat(after.at("/data/library/items/edges/0/orderKey").asString())
          .isGreaterThan(edge.path("orderKey").asString());
      var all =
          http.execute(
              bearer,
              """
              { library(id: "%s") { items(first: 10, sort: {by: TITLE, direction: ASC}, filter: {unmatched: true}) {
                edges { cursor orderKey node { ... on Movie { id } } }
              } } }
              """
                  .formatted(library.getId()));
      assertThat(all.at("/data/library/items/edges/1/orderKey").asString())
          .isEqualTo(edge.path("orderKey").asString());
    } finally {
      new ActiveSubscriptions(metrics).awaitNoneActive();
      auth.deleteIdentity(identity);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "TITLE,ASC",
    "TITLE,DESC",
    "ADDED,ASC",
    "ADDED,DESC",
    "RELEASE_DATE,ASC",
    "RELEASE_DATE,DESC",
    "RUNTIME,ASC",
    "RUNTIME,DESC",
    "LAST_WATCHED,ASC",
    "LAST_WATCHED,DESC"
  })
  @DisplayName(
      "Should keep order keys and cursors consistent when paging in either direction under any sort")
  void shouldKeepOrderKeysAndCursorsConsistentWhenPagingInEitherDirection(
      OrderMediaBy by, SortDirection direction) {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var created = new ArrayList<Movie>();
    var titles = new String[] {"a", "A", "aé", "ä", null};
    for (int i = 0; i < titles.length; i++) {
      created.add(
          movies.saveAndFlush(
              Movie.builder()
                  .title(titles[i])
                  .titleSort(titles[i])
                  .runtime(i % 2 == 0 ? null : 90)
                  .releaseDate(i % 2 == 0 ? null : LocalDate.of(2020, 1, 1))
                  .library(library)
                  .build()));
    }

    var identity = auth.createIdentity();
    var bearer = auth.profileBearer(identity);
    try (var http =
        new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)))) {
      for (var movie : List.of(created.getFirst(), created.get(2))) {
        var marked =
            http.execute(
                bearer,
                "mutation { markWatched(input: {itemId: \"%s\"}) { userErrors { __typename } } }"
                    .formatted(movie.getId()));
        assertThat(marked.at("/data/markWatched/userErrors").isEmpty())
            .as(marked.toPrettyString())
            .isTrue();
      }

      var query =
          """
          { library(id: "%s") { items(%%s, sort: {by: %s, direction: %s}) {
            edges { cursor orderKey node { ... on Movie { id } } }
            pageInfo { startCursor endCursor hasNextPage hasPreviousPage }
          } } }
          """
              .formatted(library.getId(), by.name(), direction.name());
      var full = http.execute(bearer, query.formatted("first: 10"));
      assertThat(full.has("errors")).as(full.toPrettyString()).isFalse();
      assertPageCursorsMatchEdges(full.at("/data/library/items"));
      var edges = full.at("/data/library/items/edges");
      var keys = edges.valueStream().map(edge -> edge.path("orderKey").asString()).toList();
      assertThat(keys).hasSize(5).doesNotHaveDuplicates().isSorted();
      var ids = edges.valueStream().map(edge -> edge.at("/node/id").asString()).toList();
      for (int i = 0; i < edges.size(); i++) {
        var cursor = edges.get(i).path("cursor").asString();
        var next =
            http.execute(bearer, query.formatted("first: 10, after: \"%s\"".formatted(cursor)));
        assertThat(next.has("errors")).as(next.toPrettyString()).isFalse();
        assertPageCursorsMatchEdges(next.at("/data/library/items"));
        assertThat(next.at("/data/library/items/pageInfo/hasNextPage").asBoolean()).isFalse();
        assertThat(
                next.at("/data/library/items/edges")
                    .valueStream()
                    .map(edge -> edge.at("/node/id").asString())
                    .toList())
            .as("items after %s under %s %s", i, by, direction)
            .isEqualTo(ids.subList(i + 1, ids.size()));
        var previous =
            http.execute(bearer, query.formatted("last: 10, before: \"%s\"".formatted(cursor)));
        assertThat(previous.has("errors")).as(previous.toPrettyString()).isFalse();
        assertPageCursorsMatchEdges(previous.at("/data/library/items"));
        assertThat(previous.at("/data/library/items/pageInfo/hasPreviousPage").asBoolean())
            .isFalse();
        assertThat(
                previous
                    .at("/data/library/items/edges")
                    .valueStream()
                    .map(edge -> edge.at("/node/id").asString())
                    .toList())
            .as("items before %s under %s %s", i, by, direction)
            .isEqualTo(ids.subList(0, i));
      }
    } finally {
      auth.deleteIdentity(identity);
    }
  }

  private void assertPageCursorsMatchEdges(JsonNode connection) {
    var edges = connection.path("edges");
    var pageInfo = connection.path("pageInfo");
    if (edges.isEmpty()) {
      assertThat(pageInfo.path("startCursor").isNull()).isTrue();
      assertThat(pageInfo.path("endCursor").isNull()).isTrue();
      return;
    }

    assertThat(pageInfo.path("startCursor")).isEqualTo(edges.get(0).path("cursor"));
    assertThat(pageInfo.path("endCursor")).isEqualTo(edges.get(edges.size() - 1).path("cursor"));
  }

  @Test
  @DisplayName("Should place the parent series when the selected Profile watches an episode")
  void shouldPlaceTheParentSeriesWhenTheSelectedProfileWatchesAnEpisode() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var series =
        seriesRepository.saveAndFlush(
            Series.builder().title("Series").titleSort("Series").library(library).build());
    var season =
        seasons.saveAndFlush(
            Season.builder().seasonNumber(1).series(series).library(library).build());
    var episode =
        episodes.saveAndFlush(
            Episode.builder()
                .episodeNumber(1)
                .title("Pilot")
                .season(season)
                .library(library)
                .files(
                    Set.of(
                        MediaFile.builder()
                            .libraryId(library.getId())
                            .status(MediaFileStatus.MATCHED)
                            .filename("pilot.mkv")
                            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                            .build()))
                .build());
    var identity = auth.createIdentity();
    var bearer = auth.profileBearer(identity);
    try (var http =
            new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
        var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer)) {
      socket.subscribe(
          "series",
          """
          subscription { libraryItemUpdated(libraryId: "%s") {
            itemId kind item { ... on Series { selectedProfileState { watchState { watchStatus lastWatchedAt } } } }
            placement(sort: {by: LAST_WATCHED, direction: DESC}, filter: {watchStatus: WATCHED}) {
              ... on MediaEdge { cursor orderKey node { ... on Series { id } } }
            }
            excluded: placement(filter: {watchStatus: UNWATCHED}) { __typename ... on RemovedFromList { nodeId } }
          } }
          """
              .formatted(library.getId()));
      new ActiveSubscriptions(metrics).awaitCount("libraryItemUpdated", 1);
      var marked =
          http.execute(
              bearer,
              "mutation { markWatched(input: {itemId: \"%s\"}) { userErrors { __typename } } }"
                  .formatted(episode.getId()));
      assertThat(marked.at("/data/markWatched/userErrors").isEmpty())
          .as(marked.toPrettyString())
          .isTrue();
      var message = socket.nextMessageFor("series");
      assertThat(message.path("payload").has("errors")).as(message.toPrettyString()).isFalse();
      var change = message.at("/payload/data/libraryItemUpdated");
      assertThat(change.path("itemId").asString()).isEqualTo(series.getId().toString());
      assertThat(change.path("kind").asString()).isEqualTo("SERIES");
      assertThat(change.at("/placement/node/id").asString()).isEqualTo(series.getId().toString());
      assertThat(change.at("/excluded/__typename").asString()).isEqualTo("RemovedFromList");
      assertThat(change.at("/excluded/nodeId").asString()).isEqualTo(series.getId().toString());
      assertThat(change.at("/item/selectedProfileState/watchState/watchStatus").asString())
          .isEqualTo("WATCHED");
      var query =
          http.execute(
              bearer,
              """
              { library(id: "%s") { items(first: 10, sort: {by: LAST_WATCHED, direction: DESC}, filter: {watchStatus: WATCHED}) {
                edges { cursor orderKey node { ... on Series { id } } }
              } } }
              """
                  .formatted(library.getId()));
      assertThat(query.has("errors")).as(query.toPrettyString()).isFalse();
      assertThat(query.at("/data/library/items/edges/0/node/id").asString())
          .isEqualTo(series.getId().toString());
      assertThat(query.at("/data/library/items/edges/0")).isEqualTo(change.at("/placement"));
    } finally {
      new ActiveSubscriptions(metrics).awaitNoneActive();
      auth.deleteIdentity(identity);
    }
  }
}
