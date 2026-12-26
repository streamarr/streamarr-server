package com.streamarr.server.services.visibility;

import static com.streamarr.server.jooq.generated.tables.Household.HOUSEHOLD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.fixtures.SessionProgressFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** A restricted Profile browses lists that also hold titles above its ceiling (ADR 0015). */
@Tag("IntegrationTest")
@DisplayName("Restricted List Integration Tests")
class RestrictedListIT extends AbstractIntegrationTest {

  private static final Instant FIRST_ARRIVAL = Instant.parse("2020-01-01T00:00:00Z");
  private static final LocalDate FIRST_RELEASE = LocalDate.of(2000, 1, 1);

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private SessionProgressRepository sessionProgressRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;

  private TestIdentity adult;
  private TestIdentity kid;

  @BeforeEach
  void createAdultAndKid() {
    adult = authTestSupport.createIdentity();
    kid =
        authTestSupport.createIdentityWatchingAs(
            adult, ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(10));
  }

  @AfterEach
  void deleteAdultAndKid() {
    authTestSupport.deleteIdentity(adult);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "TITLE        | Apple,Banana,Cherry,Elderberry",
        "ADDED        | Elderberry,Apple,Cherry,Banana",
        "RELEASE_DATE | Banana,Elderberry,Apple,Cherry",
        "RUNTIME      | Cherry,Banana,Elderberry,Apple"
      })
  @DisplayName("Should fill every page with visible titles when hidden titles lie between them")
  void shouldFillEveryPageWithVisibleTitlesWhenHiddenTitlesLieBetweenThem(
      String sort, String expected) {
    var visible = List.of(expected.split(","));
    var library = storeFruitMovies();
    var query =
        "{ library(id: \"%s\") { items(%s, sort: {by: %s}) {"
            + " edges { cursor node { ... on Movie { title } } }"
            + " pageInfo { hasNextPage hasPreviousPage } } } }";

    var first = ask(kid, query.formatted(library.getId(), "first: 3", sort)).at("/library/items");
    assertThat(titles(first)).isEqualTo(visible.subList(0, 3));
    assertThat(first.at("/pageInfo/hasNextPage").asBoolean()).isTrue();

    var after = "first: 3, after: " + first.at("/edges/2/cursor");
    var second = ask(kid, query.formatted(library.getId(), after, sort)).at("/library/items");
    assertThat(titles(second)).isEqualTo(visible.subList(3, 4));
    assertThat(second.at("/pageInfo/hasNextPage").asBoolean()).isFalse();
    assertThat(second.at("/pageInfo/hasPreviousPage").asBoolean()).isTrue();

    var last = ask(kid, query.formatted(library.getId(), "last: 3", sort)).at("/library/items");
    assertThat(titles(last)).isEqualTo(visible.subList(1, 4));
    assertThat(last.at("/pageInfo/hasPreviousPage").asBoolean()).isTrue();
  }

  @Test
  @DisplayName("Should count only visible titles when the Profile is restricted")
  void shouldCountOnlyVisibleTitlesWhenProfileIsRestricted() {
    var library = storeFruitMovies();

    var kidLibrary = ask(kid, countsOf(library)).path("library");
    assertThat(kidLibrary.path("itemCount").asInt()).isEqualTo(4);
    assertThat(letters(kidLibrary)).containsExactly("A 1", "B 1", "C 1", "E 1");

    var adultLibrary = ask(adult, countsOf(library)).path("library");
    assertThat(adultLibrary.path("itemCount").asInt()).isEqualTo(9);
    assertThat(letters(adultLibrary))
        .containsExactly("A 2", "B 2", "C 1", "D 1", "E 1", "F 1", "G 1");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        " 0 | G,TV-G,TV-Y",
        " 6 | G,TV-G,TV-Y",
        " 7 | G,TV-G,TV-Y,TV-Y7,TV-Y7-FV",
        " 9 | G,TV-G,TV-Y,TV-Y7,TV-Y7-FV",
        "10 | G,PG,TV-G,TV-PG,TV-Y,TV-Y7,TV-Y7-FV",
        "12 | G,PG,TV-G,TV-PG,TV-Y,TV-Y7,TV-Y7-FV",
        "13 | G,PG,PG-13,TV-G,TV-PG,TV-Y,TV-Y7,TV-Y7-FV",
        "14 | G,PG,PG-13,TV-14,TV-G,TV-PG,TV-Y,TV-Y7,TV-Y7-FV",
        "16 | G,PG,PG-13,TV-14,TV-G,TV-PG,TV-Y,TV-Y7,TV-Y7-FV",
        "17 | G,PG,PG-13,R,TV-14,TV-G,TV-MA,TV-PG,TV-Y,TV-Y7,TV-Y7-FV",
        "18 | G,NC-17,PG,PG-13,R,TV-14,TV-G,TV-MA,TV-PG,TV-Y,TV-Y7,TV-Y7-FV"
      })
  @DisplayName("Should list and count the ratings up to the ceiling when a title has any rating")
  void shouldListAndCountRatingsUpToCeilingWhenTitleHasAnyRating(int ceiling, String expected) {
    var movies = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var shows = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    for (var rating : ratingsOfEveryKind()) {
      var title = rating.country() == null ? "No country" : rating.value();
      storeMovie(movies, title + suffix(rating), rating);
      storeSeries(shows, title + suffix(rating), rating);
    }

    storeMovie(movies, "No rating", null);
    storeSeries(shows, "No rating", null);
    storeCeiling(ceiling);

    for (var library : List.of(movies, shows)) {
      var answer =
          ask(
                  kid,
                  "{ library(id: \"%s\") { itemCount items(first: 50) { edges { node { ... on Movie { title } ... on Series { title } } } } } }"
                      .formatted(library.getId()))
              .path("library");

      assertThat(titles(answer.path("items"))).containsExactlyInAnyOrder(expected.split(","));
      assertThat(answer.path("itemCount").asInt()).isEqualTo(expected.split(",").length);
    }
  }

  @Test
  @DisplayName("Should continue from the same place when the ceiling is lowered between two pages")
  void shouldContinueFromSamePlaceWhenCeilingIsLoweredBetweenTwoPages() {
    var library = storeFruitMovies();
    var query =
        "{ library(id: \"%s\") { items(first: 3%s) { edges { cursor node { ... on Movie { title } } } } } }";
    storeCeiling(18);
    var first = ask(kid, query.formatted(library.getId(), "")).at("/library/items");
    assertThat(titles(first)).containsExactly("Apple", "Avocado", "Banana");

    storeCeiling(10);

    var after = ", after: " + first.at("/edges/1/cursor");
    assertThat(titles(ask(kid, query.formatted(library.getId(), after)).at("/library/items")))
        .containsExactly("Banana", "Cherry", "Elderberry");
  }

  @Test
  @DisplayName("Should leave hidden titles out of Recently added when the Profile is restricted")
  void shouldLeaveHiddenTitlesOutOfRecentlyAddedWhenProfileIsRestricted() {
    var movies = storeFruitMovies();
    var shows = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    storeEpisode(storeSeries(shows, "Adult show", us("TV-MA")));
    storeEpisode(storeSeries(shows, "Kid show", us("TV-Y")));
    var query =
        "{ library(id: \"%s\") { recentlyAdded(first: 3) { edges { node { item {"
            + " ... on Movie { title } ... on Episode { season { series { title } } } } } }"
            + " pageInfo { hasNextPage } } } }";

    var newMovies = ask(kid, query.formatted(movies.getId())).at("/library/recentlyAdded");
    assertThat(newMovies.path("edges"))
        .extracting(edge -> edge.at("/node/item/title").asString())
        .containsExactly("Banana", "Cherry", "Apple");
    assertThat(newMovies.at("/pageInfo/hasNextPage").asBoolean()).isTrue();

    var newShows = ask(kid, query.formatted(shows.getId())).at("/library/recentlyAdded");
    assertThat(newShows.path("edges"))
        .extracting(edge -> edge.at("/node/item/season/series/title").asString())
        .containsExactly("Kid show");
    assertThat(newShows.at("/pageInfo/hasNextPage").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("Should leave hidden titles out of watched titles when the Profile is restricted")
  void shouldLeaveHiddenTitlesOutOfWatchedTitlesWhenProfileIsRestricted() {
    var watched = storeWatchedTitlesOfKid();

    var page =
        ask(
                kid,
                "{ continueWatching(first: 1) { edges { node { __typename ... on Movie { id } ... on Episode { id } } } pageInfo { hasNextPage } } }")
            .path("continueWatching");
    assertThat(page.at("/edges/0/node/id").asString()).isEqualTo(watched.episode().toString());
    assertThat(page.at("/pageInfo/hasNextPage").asBoolean()).isTrue();
    assertThat(continueWatching(kid)).containsExactly(watched.episode(), watched.movie());

    assertThat(activityOfKid(kid)).containsExactly(watched.episodeFile(), watched.movieFile());
    assertThat(activityOfKid(adult)).hasSize(5);
  }

  @Test
  @DisplayName("Should answer with empty lists when the Household's rating region is blank")
  void shouldAnswerWithEmptyListsWhenHouseholdRatingRegionIsBlank() {
    var library = storeFruitMovies();
    storeWatchedTitlesOfKid();
    storeRatingRegion(" ");

    var answer =
        ask(
            kid,
            "{ library(id: \"%s\") { itemCount alphabetIndex { letter } items(first: 5) { edges { cursor } pageInfo { hasNextPage } }"
                    .formatted(library.getId())
                + " recentlyAdded(first: 5) { edges { cursor } } } }");

    assertThat(answer.at("/library/itemCount").asInt()).isZero();
    assertThat(answer.at("/library/alphabetIndex")).isEmpty();
    assertThat(answer.at("/library/items/edges")).isEmpty();
    assertThat(answer.at("/library/items/pageInfo/hasNextPage").asBoolean()).isFalse();
    assertThat(answer.at("/library/recentlyAdded/edges")).isEmpty();
    assertThat(continueWatching(kid)).isEmpty();
    assertThat(activityOfKid(kid)).isEmpty();
  }

  @Test
  @DisplayName("Should answer as an empty library when every title is hidden")
  void shouldAnswerAsEmptyLibraryWhenEveryTitleIsHidden() {
    var hidden = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    storeFile(storeMovie(hidden, "Avocado", us("R")).getId(), hidden);
    var empty = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var query =
        "{ library(id: \"%s\") { itemCount alphabetIndex { letter count }"
            + " items(first: 5) { edges { cursor } pageInfo { hasNextPage hasPreviousPage startCursor endCursor } }"
            + " recentlyAdded(first: 5) { edges { cursor } pageInfo { hasNextPage hasPreviousPage startCursor endCursor } } } }";

    assertThat(ask(kid, query.formatted(hidden.getId())))
        .isEqualTo(ask(kid, query.formatted(empty.getId())));
  }

  private record WatchedTitles(UUID movie, UUID movieFile, UUID episode, UUID episodeFile) {}

  /** Oldest first: a hidden movie, a visible movie, a hidden and a visible episode, a lost file. */
  private WatchedTitles storeWatchedTitlesOfKid() {
    var movies = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var shows = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    watch(storeFile(storeMovie(movies, "Hidden movie", us("R")).getId(), movies));
    var movie = storeMovie(movies, "Visible movie", us("PG"));
    var movieFile = storeFile(movie.getId(), movies);
    watch(movieFile);
    watch(storeEpisode(storeSeries(shows, "Adult show", us("TV-MA"))));
    var episodeFile = storeEpisode(storeSeries(shows, "Kid show", us("TV-Y")));
    watch(episodeFile);
    watch(storeFile(null, movies));
    return new WatchedTitles(
        movie.getId(), movieFile.getId(), episodeFile.getMediaId(), episodeFile.getId());
  }

  /** Each sort puts the visible movies in another order, with hidden ones between them. */
  private Library storeFruitMovies() {
    var arrivals = List.of(2, 1, 6, 3, 4, 5, 0, 7, 8);
    var releases = List.of(4, 1, 0, 3, 6, 5, 2, 7, 8);
    var runtimes = List.of(6, 1, 2, 3, 0, 5, 4, 7, 8);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var ratings =
        Stream.of("G", "R", "TV-Y7", "PG-13", "PG", null, "TV-PG", "NC-17", "NR").toList();
    var titles =
        List.of(
            "Apple",
            "Avocado",
            "Banana",
            "Blackberry",
            "Cherry",
            "Date",
            "Elderberry",
            "Fig",
            "Grape");
    for (var rank = 0; rank < titles.size(); rank++) {
      var movie =
          movieRepository.saveAndFlush(
              Movie.builder()
                  .title(titles.get(rank))
                  .titleSort(titles.get(rank))
                  .contentRating(us(ratings.get(rank)))
                  .addedAt(FIRST_ARRIVAL.plusSeconds(arrivals.get(rank)))
                  .releaseDate(FIRST_RELEASE.plusDays(releases.get(rank)))
                  .runtime(60 + runtimes.get(rank))
                  .library(library)
                  .build());
      storeFile(movie.getId(), library);
    }

    return library;
  }

  private static List<ContentRating> ratingsOfEveryKind() {
    var known =
        Stream.of(
            "G",
            "TV-G",
            "TV-Y",
            "TV-Y7",
            "TV-Y7-FV",
            "PG",
            "TV-PG",
            "PG-13",
            "TV-14",
            "R",
            "TV-MA",
            "NC-17");
    var unknown = Stream.of("NR", "UR", "Unrated", "pg", "12A", "");
    return Stream.concat(
            Stream.concat(known, unknown).map(RestrictedListIT::us),
            Stream.of(new ContentRating("BBFC", "PG", "GB"), new ContentRating("MPAA", "PG", null)))
        .toList();
  }

  private static String suffix(ContentRating rating) {
    return "GB".equals(rating.country()) ? " of GB" : "";
  }

  private static ContentRating us(String value) {
    return value == null ? null : new ContentRating("MPAA", value, "US");
  }

  private Movie storeMovie(Library library, String title, ContentRating rating) {
    return movieRepository.saveAndFlush(
        Movie.builder()
            .title(title)
            .titleSort(title)
            .contentRating(rating)
            .library(library)
            .build());
  }

  private Series storeSeries(Library library, String title, ContentRating rating) {
    return seriesRepository.saveAndFlush(
        Series.builder()
            .title(title)
            .titleSort(title)
            .contentRating(rating)
            .addedAt(FIRST_ARRIVAL)
            .library(library)
            .build());
  }

  private MediaFile storeEpisode(Series series) {
    var library = series.getLibrary();
    var season =
        seasonRepository.saveAndFlush(
            Season.builder()
                .title("Season 1")
                .seasonNumber(1)
                .series(series)
                .addedAt(FIRST_ARRIVAL)
                .library(library)
                .build());
    var episode =
        episodeRepository.saveAndFlush(
            Episode.builder()
                .title("Episode 1")
                .episodeNumber(1)
                .season(season)
                .addedAt(FIRST_ARRIVAL)
                .library(library)
                .build());
    return storeFile(episode.getId(), library);
  }

  private MediaFile storeFile(UUID mediaId, Library library) {
    return mediaFileRepository.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .mediaId(mediaId)
            .status(mediaId == null ? MediaFileStatus.UNMATCHED : MediaFileStatus.MATCHED)
            .filename("file.mkv")
            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
            .build());
  }

  private void watch(MediaFile file) {
    sessionProgressRepository.saveAndFlush(
        SessionProgressFixture.progressBuilder(kid.profile().getId(), file.getId())
            .positionSeconds(3600)
            .build());
  }

  private static String countsOf(Library library) {
    return "{ library(id: \"%s\") { itemCount alphabetIndex { letter count } } }"
        .formatted(library.getId());
  }

  private static List<String> letters(JsonNode library) {
    return library
        .path("alphabetIndex")
        .valueStream()
        .map(letter -> letter.path("letter").asString() + " " + letter.path("count").asInt())
        .toList();
  }

  private static List<String> titles(JsonNode connection) {
    return connection
        .path("edges")
        .valueStream()
        .map(edge -> edge.at("/node/title").asString())
        .toList();
  }

  private List<UUID> continueWatching(TestIdentity viewer) {
    return ask(
            viewer,
            "{ continueWatching { edges { node { ... on Movie { id } ... on Episode { id } } } } }")
        .at("/continueWatching/edges")
        .valueStream()
        .map(edge -> UUID.fromString(edge.at("/node/id").asString()))
        .toList();
  }

  private List<UUID> activityOfKid(TestIdentity viewer) {
    return ask(
            viewer,
            "{ profileActivity(profileId: \"%s\", first: 10) { edges { node { mediaFileId } } } }"
                .formatted(kid.profile().getId()))
        .at("/profileActivity/edges")
        .valueStream()
        .map(edge -> UUID.fromString(edge.at("/node/mediaFileId").asString()))
        .toList();
  }

  private JsonNode ask(TestIdentity viewer, String document) {
    try {
      var response =
          mockMvc
              .perform(graphqlRequest(authTestSupport.profileBearer(viewer), document))
              .andReturn()
              .getResponse();
      var answer = objectMapper.readTree(response.getContentAsString());
      assertThat(answer.path("errors")).as(answer.toPrettyString()).isEmpty();
      return answer.path("data");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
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
