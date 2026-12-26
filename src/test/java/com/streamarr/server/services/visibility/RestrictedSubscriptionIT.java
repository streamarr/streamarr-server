package com.streamarr.server.services.visibility;

import static com.streamarr.server.jooq.generated.tables.Household.HOUSEHOLD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.SeriesService;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemCountChangedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * A restricted Profile holds live subscriptions while titles above its ceiling change (ADR 0015).
 * Each test changes a hidden title first and a visible one second. The first message has to be
 * about the visible title.
 */
@Tag("IntegrationTest")
@DisplayName("Restricted Subscription Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RestrictedSubscriptionIT extends AbstractIntegrationTest {

  private static final Instant ARRIVAL = Instant.parse("2020-01-01T00:00:00Z");
  private static final String ITEM_CHANGE =
      " itemId item { ... on Movie { title } ... on Series { title } }"
          + " placement { __typename ... on MediaEdge { node { ... on Movie { id } ... on Series { id } } }"
          + " ... on RemovedFromList { nodeId } } ";

  private static final String COUNTS = " itemCount alphabetIndex { letter count } ";

  @LocalServerPort private int port;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private MovieService movieService;
  @Autowired private SeriesService seriesService;
  @Autowired private ArtworkRequestService artworkRequestService;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;

  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private TestIdentity adult;
  private TestIdentity kid;
  private Library library;

  @BeforeEach
  void createAdultAndKid() {
    adult = authTestSupport.createIdentity();
    kid =
        authTestSupport.createIdentityWatchingAs(
            adult, ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(10));
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
  }

  @AfterEach
  void closeSockets() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    authTestSupport.deleteIdentity(adult);
  }

  @Test
  @DisplayName("Should announce only a visible title when titles are added")
  void shouldAnnounceOnlyVisibleTitleWhenTitlesAreAdded() {
    var kidSocket = subscribe(kid, "libraryItemAdded", ITEM_CHANGE);
    var adultSocket = subscribe(adult, "libraryItemAdded", ITEM_CHANGE);

    var hidden = addMovie("Hidden", "R");
    var visible = addMovie("Visible", "PG");

    assertThat(next(kidSocket, "libraryItemAdded").at("/item/title").asString())
        .isEqualTo("Visible");
    assertThat(changedItem(adultSocket, "libraryItemAdded")).isEqualTo(hidden.getId());
    assertThat(changedItem(adultSocket, "libraryItemAdded")).isEqualTo(visible.getId());
  }

  @Test
  @DisplayName("Should announce only a visible title when titles are updated")
  void shouldAnnounceOnlyVisibleTitleWhenTitlesAreUpdated() {
    var hidden = storeMovie("Hidden", "R");
    var unrated = storeMovie("Unrated", null);
    var visible = storeMovie("Visible", "PG");
    var kidSocket = subscribe(kid, "libraryItemUpdated", ITEM_CHANGE);

    refresh(hidden, "R");
    refresh(unrated, null);
    refresh(visible, "PG");

    var change = next(kidSocket, "libraryItemUpdated");
    assertThat(change.at("/item/title").asString()).isEqualTo("Visible");
    assertThat(change.at("/placement/__typename").asString()).isEqualTo("MediaEdge");
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName("Should take a title out of the list once when a new rating hides it")
  void shouldTakeTitleOutOfListOnceWhenNewRatingHidesIt(MediaType kind) {
    useLibraryOf(kind);
    var reRated = store(kind, "Re-rated", "PG");
    var visible = store(kind, "Visible", "PG");
    var kidSocket = subscribe(kid, "libraryItemUpdated", ITEM_CHANGE);

    refresh(kind, reRated, "R");
    refresh(kind, reRated, "R");
    refresh(kind, visible, "PG");

    var removal = next(kidSocket, "libraryItemUpdated");
    assertThat(removal.path("itemId").asString()).isEqualTo(reRated.toString());
    assertThat(removal.path("item").isNull()).isTrue();
    assertThat(removal.at("/placement/nodeId").asString()).isEqualTo(reRated.toString());
    assertThat(changedItem(kidSocket, "libraryItemUpdated")).isEqualTo(visible);
  }

  @Test
  @DisplayName("Should bring a title into the list when a new rating shows it")
  void shouldBringTitleIntoListWhenNewRatingShowsIt() {
    var reRated = storeMovie("Re-rated", "R");
    var kidSocket = subscribe(kid, "libraryItemUpdated", ITEM_CHANGE);

    refresh(reRated, "PG");

    var change = next(kidSocket, "libraryItemUpdated");
    assertThat(change.at("/item/title").asString()).isEqualTo("Re-rated");
    assertThat(change.at("/placement/node/id").asString()).isEqualTo(reRated.getId().toString());
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName("Should announce only a visible title when titles are deleted")
  void shouldAnnounceOnlyVisibleTitleWhenTitlesAreDeleted(MediaType kind) {
    useLibraryOf(kind);
    var hidden = store(kind, "Hidden", "R");
    var unrated = store(kind, "Unrated", null);
    var visible = store(kind, "Visible", "PG");
    var kidSocket = subscribe(kid, "libraryItemRemoved", " itemId ");
    var adultSocket = subscribe(adult, "libraryItemRemoved", " itemId ");

    for (var itemId : List.of(hidden, unrated, visible)) {
      delete(kind, itemId);
    }

    assertThat(changedItem(kidSocket, "libraryItemRemoved")).isEqualTo(visible);
    assertThat(changedItem(adultSocket, "libraryItemRemoved")).isEqualTo(hidden);
    assertThat(changedItem(adultSocket, "libraryItemRemoved")).isEqualTo(unrated);
  }

  @Test
  @DisplayName("Should announce counts only when the number of visible titles changed")
  void shouldAnnounceCountsOnlyWhenNumberOfVisibleTitlesChanged() {
    storeMovie("Apple", "PG");
    var kidSocket = subscribe(kid, "libraryItemCountChanged", " itemCount ");
    var adultSocket = subscribe(adult, "libraryItemCountChanged", " itemCount ");

    storeMovie("Hidden", "R");
    announceCounts();
    assertThat(next(adultSocket, "libraryItemCountChanged").path("itemCount").asInt()).isEqualTo(2);
    awaitDeliveries(kidSocket);
    storeMovie("Visible", "PG");
    announceCounts();

    assertThat(next(kidSocket, "libraryItemCountChanged").path("itemCount").asInt()).isEqualTo(2);
    assertThat(deliveriesTo(kidSocket)).hasSize(1);
  }

  @ParameterizedTest
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "SERIES"})
  @DisplayName("Should announce counts by the new ceiling when it changed on an open socket")
  void shouldAnnounceCountsByNewCeilingWhenItChangedOnOpenSocket(MediaType kind) {
    useLibraryOf(kind);
    var parental = store(kind, "Apple", "PG");
    storeCeiling(0);
    var kidSocket = subscribe(kid, "libraryItemCountChanged", COUNTS);

    storeCeiling(10);
    delete(kind, parental);
    announceCounts();

    var notice = next(kidSocket, "libraryItemCountChanged");
    assertThat(notice.path("itemCount").asInt()).isZero();
    assertThat(notice.path("alphabetIndex")).isEmpty();
  }

  @Test
  @DisplayName("Should announce no counts for a hidden title when the ceiling was lowered before")
  void shouldAnnounceNoCountsForHiddenTitleWhenCeilingWasLoweredBefore() {
    storeMovie("Apple", "PG");
    storeCeiling(13);
    storeMovie("Banana", "PG-13");
    var kidSocket = subscribe(kid, "libraryItemCountChanged", COUNTS);
    var adultSocket = subscribe(adult, "libraryItemCountChanged", COUNTS);

    storeCeiling(10);
    storeMovie("Cherry", "R");
    announceCounts();
    assertThat(next(adultSocket, "libraryItemCountChanged").path("itemCount").asInt()).isEqualTo(3);
    awaitDeliveries(kidSocket);
    storeMovie("Date", "G");
    announceCounts();

    var notice = next(kidSocket, "libraryItemCountChanged");
    assertThat(notice.path("itemCount").asInt()).isEqualTo(2);
    assertThat(notice.path("alphabetIndex"))
        .extracting(entry -> entry.path("letter").asString())
        .containsExactly("A", "D");
    assertThat(deliveriesTo(kidSocket)).hasSize(1);
  }

  @Test
  @DisplayName("Should place only a visible title when Recently added changes")
  void shouldPlaceOnlyVisibleTitleWhenRecentlyAddedChanges() {
    var hidden = storeMovie("Hidden", "R");
    var visible = storeMovie("Visible", "PG");
    var kidSocket =
        subscribe(
            kid,
            "recentlyAddedMediaChanged",
            " placement { ... on RecentlyAddedEdge { node { id } } ... on RemovedFromList { nodeId } } ");

    announceArrival(hidden);
    announceArrival(visible);
    assertThat(next(kidSocket, "recentlyAddedMediaChanged").at("/placement/node/id").asString())
        .isEqualTo(visible.getId().toString());

    refresh(visible, "R");
    assertThat(next(kidSocket, "recentlyAddedMediaChanged").at("/placement/nodeId").asString())
        .isEqualTo(visible.getId().toString());
  }

  @Test
  @DisplayName("Should name only visible titles when the Profile's watch state changes")
  void shouldNameOnlyVisibleTitlesWhenWatchStateOfProfileChanges() {
    var hidden = storeMovie("Hidden", "R");
    var visible = storeMovie("Visible", "PG");
    var kidSocket =
        subscribeTo(
            kid,
            "watchStateChanged",
            "subscription { watchStateChanged { items { ... on Movie { id } }"
                + " continueWatching { ... on RemovedFromList { nodeId } } } }");

    announceWatchState(Set.of(hidden.getId()));
    announceWatchState(Set.of(hidden.getId(), visible.getId()));

    var change = next(kidSocket, "watchStateChanged");
    assertThat(change.path("items")).hasSize(1);
    assertThat(change.at("/items/0/id").asString()).isEqualTo(visible.getId().toString());
    assertThat(change.path("continueWatching")).hasSize(1);
    assertThat(change.at("/continueWatching/0/nodeId").asString())
        .isEqualTo(visible.getId().toString());
  }

  @Test
  @DisplayName("Should judge each change by the new ceiling when the ceiling changes meanwhile")
  void shouldJudgeEachChangeByNewCeilingWhenCeilingChangesMeanwhile() {
    var parental = storeMovie("Parental guidance", "PG");
    var general = storeMovie("General audience", "G");
    var kidSocket = subscribe(kid, "libraryItemUpdated", ITEM_CHANGE);

    storeCeiling(0);
    refresh(parental, "PG");
    refresh(general, "G");

    assertThat(changedItem(kidSocket, "libraryItemUpdated")).isEqualTo(general.getId());
  }

  @Test
  @DisplayName("Should announce nothing while the Household's rating region is blank")
  void shouldAnnounceNothingWhileHouseholdRatingRegionIsBlank() {
    var before = storeMovie("Before", "G");
    var after = storeMovie("After", "G");
    var kidSocket = subscribe(kid, "libraryItemUpdated", ITEM_CHANGE);

    storeRatingRegion(" ");
    refresh(before, "G");
    refresh(after, "R");
    awaitDeliveries(kidSocket);
    storeRatingRegion("US");
    refresh(before, "G");

    assertThat(changedItem(kidSocket, "libraryItemUpdated")).isEqualTo(before.getId());
    assertThat(deliveriesTo(kidSocket)).hasSize(1);
  }

  private GraphQlTransportWsTestClient subscribe(
      TestIdentity viewer, String field, String selection) {
    return subscribeTo(
        viewer,
        field,
        "subscription { %s(libraryId: \"%s\") {%s} }".formatted(field, library.getId(), selection));
  }

  private GraphQlTransportWsTestClient subscribeTo(
      TestIdentity viewer, String field, String document) {
    var active = new ActiveSubscriptions(meterRegistry);
    var expected = (int) active.count(field) + 1;
    var socket =
        GraphQlTransportWsTestClient.connectWithBearer(port, authTestSupport.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(field, document);
    active.awaitCount(field, expected);
    return socket;
  }

  private static JsonNode next(GraphQlTransportWsTestClient socket, String field) {
    var message = socket.nextMessageFor(field);
    assertThat(message.path("payload").has("errors")).as(message.toPrettyString()).isFalse();
    return message.at("/payload/data/" + field);
  }

  private static UUID changedItem(GraphQlTransportWsTestClient socket, String field) {
    return UUID.fromString(next(socket, field).path("itemId").asString());
  }

  private static List<JsonNode> deliveriesTo(GraphQlTransportWsTestClient socket) {
    return socket.receivedMessages().stream()
        .filter(message -> message.path("type").asString().equals("next"))
        .toList();
  }

  /** Waits until a change that follows every change so far has reached another socket. */
  private void awaitDeliveries(GraphQlTransportWsTestClient socket) {
    var adultSocket = subscribe(adult, "libraryItemUpdated", " itemId ");
    var sentinel = storeMovie("Sentinel", null);
    refresh(sentinel, null);
    assertThat(changedItem(adultSocket, "libraryItemUpdated")).isEqualTo(sentinel.getId());
    socket.awaitSentMessagesHandled();
  }

  private Movie addMovie(String title, String rating) {
    return transactionTemplate.execute(_ -> {
      var movie = storeMovie(title, rating);
      events.publishEvent(LibraryItemAddedEvent.of(movie, MediaType.MOVIE));
      return movie;
    });
  }

  private void announceCounts() {
    events.publishEvent(new LibraryItemCountChangedEvent(library.getId()));
  }

  private void announceArrival(Movie movie) {
    transactionTemplate.executeWithoutResult(_ ->
        events.publishEvent(new RecentlyAddedMediaChangedEvent(library.getId(), movie.getId())));
  }

  private void announceWatchState(Set<UUID> itemIds) {
    transactionTemplate.executeWithoutResult(_ ->
        events.publishEvent(
            new WatchStateChangedEvent(kid.account().getId(), kid.profile().getId(), itemIds)));
  }

  private void useLibraryOf(MediaType kind) {
    if (kind == MediaType.SERIES) {
      library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    }
  }

  private void delete(MediaType kind, UUID itemId) {
    if (kind == MediaType.MOVIE) {
      movieService.tryDeleteMovieById(itemId);
      return;
    }

    seriesService.deleteSeriesById(itemId);
  }

  private UUID store(MediaType kind, String title, String rating) {
    return kind == MediaType.MOVIE
        ? storeMovie(title, rating).getId()
        : seriesRepository
            .saveAndFlush(
                Series.builder()
                    .title(title)
                    .titleSort(title)
                    .contentRating(us(rating))
                    .library(library)
                    .build())
            .getId();
  }

  private Movie storeMovie(String title, String rating) {
    return movieRepository.saveAndFlush(
        Movie.builder()
            .title(title)
            .titleSort(title)
            .contentRating(us(rating))
            .addedAt(ARRIVAL)
            .library(library)
            .files(
                Set.of(
                    MediaFile.builder()
                        .libraryId(library.getId())
                        .status(MediaFileStatus.MATCHED)
                        .filename("movie.mkv")
                        .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                        .build()))
            .build());
  }

  private void refresh(Movie movie, String rating) {
    refresh(MediaType.MOVIE, movie.getId(), rating);
  }

  /** Stores the same title again, as a metadata refresh does, with this rating. */
  private void refresh(MediaType kind, UUID itemId, String rating) {
    try (var run = artworkRequestService.openRun("Rating test", ImageRefreshMode.PRESERVE)) {
      if (kind == MediaType.MOVIE) {
        var movie = movieRepository.findById(itemId).orElseThrow();
        var fresh = Movie.builder().title(movie.getTitle()).titleSort(movie.getTitleSort());
        movieService.refreshMovieMetadata(
            movie,
            MetadataFixture.<Movie>metadataResultBuilder()
                .entity(fresh.contentRating(us(rating)).build())
                .build(),
            run);
        return;
      }

      var series = seriesRepository.findById(itemId).orElseThrow();
      var fresh = Series.builder().title(series.getTitle()).titleSort(series.getTitleSort());
      seriesService.refreshSeriesMetadata(
          series,
          MetadataFixture.<Series>metadataResultBuilder()
              .entity(fresh.contentRating(us(rating)).build())
              .build(),
          run);
    }
  }

  private static ContentRating us(String value) {
    return value == null ? null : new ContentRating("MPAA", value, "US");
  }

  private void storeCeiling(int maximumAllowedRatingAge) {
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(PROFILE)
            .set(PROFILE.MAXIMUM_ALLOWED_RATING_AGE, maximumAllowedRatingAge)
            .where(PROFILE.ID.eq(kid.profile().getId()))
            .execute());
  }

  private void storeRatingRegion(String ratingRegion) {
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(HOUSEHOLD)
            .set(HOUSEHOLD.DEFAULT_RATING_REGION, ratingRegion)
            .where(HOUSEHOLD.ID.eq(kid.household().getId()))
            .execute());
  }
}
