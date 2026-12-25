package com.streamarr.server.services.visibility;

import static com.streamarr.server.fixtures.ImageFixture.imageBuilder;
import static com.streamarr.server.jooq.generated.tables.Household.HOUSEHOLD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.support.AuthTestSupport.bearer;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.metadata.Company;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.domain.metadata.Rating;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.repositories.CompanyRepository;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.PersonRepository;
import com.streamarr.server.repositories.RatingRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.ImageRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.streaming.WatchHistoryRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A restricted Profile looks titles up by id (ADR 0015). A hidden title has to answer as an id that
 * never existed does, so each test compares whole answers.
 */
@Tag("IntegrationTest")
@DisplayName("Restricted Lookup Integration Tests")
class RestrictedLookupIT extends AbstractIntegrationTest {

  private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;
  @Autowired private RatingRepository ratingRepository;
  @Autowired private PersonRepository personRepository;
  @Autowired private CompanyRepository companyRepository;
  @Autowired private ImageRepository imageRepository;
  @Autowired private WatchHistoryRepository watchHistoryRepository;
  @Autowired private ImageProperties imageProperties;
  @Autowired private FileSystem fileSystem;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;

  private TestIdentity adult;
  private TestIdentity kid;
  private Map<Lookup, UUID> pgTitles;
  private Map<Lookup, UUID> pg13Titles;
  private Map<Lookup, UUID> unratedTitles;

  /** Every query that takes the id of a title or of something that belongs to one. */
  private enum Lookup {
    MOVIE(
        "{ movie(id: \"%s\") { id title contentRating { value } images { imageType } library { id } } }"),
    SERIES("{ series(id: \"%s\") { id title contentRating { value } seasons { id } } }"),
    SEASON("{ season(id: \"%s\") { id title series { id title } } }"),
    EPISODE("{ episode(id: \"%s\") { id title season { id } files { id } } }"),
    RATING("{ rating(id: \"%s\") { id source value } }");

    private final String query;

    Lookup(String query) {
      this.query = query;
    }

    private String of(UUID id) {
      return query.formatted(id);
    }

    private String field() {
      return name().toLowerCase();
    }
  }

  @BeforeEach
  void storeTitlesOfEveryKind() {
    adult = authTestSupport.createIdentity();
    kid =
        authTestSupport.createIdentityWatchingAs(
            adult, ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(10));
    pgTitles = storeTitles("PG", "TV-PG");
    pg13Titles = storeTitles("PG-13", "TV-14");
    unratedTitles = storeTitles(null, null);
  }

  @AfterEach
  void deleteAdultAndKid() {
    authTestSupport.deleteIdentity(adult);
  }

  @ParameterizedTest
  @EnumSource(Lookup.class)
  @DisplayName("Should return a title when its rating is within the Kid's ceiling")
  void shouldReturnTitleWhenItsRatingIsWithinKidsCeiling(Lookup lookup) throws Exception {
    var answer = json(ask(kid, lookup.of(pgTitles.get(lookup))));

    assertThat(answer.path("errors")).isEmpty();
    assertThat(answer.at("/data/" + lookup.field() + "/id").asString())
        .isEqualTo(pgTitles.get(lookup).toString());
  }

  @ParameterizedTest
  @EnumSource(Lookup.class)
  @DisplayName("Should answer as for an unknown id when the title is above the Kid's ceiling")
  void shouldAnswerAsForUnknownIdWhenTitleIsAboveKidsCeiling(Lookup lookup) throws Exception {
    var hidden = ask(kid, lookup.of(pg13Titles.get(lookup)));

    assertSameAnswer(hidden, ask(kid, lookup.of(UUID.randomUUID())));
    assertThat(json(hidden).at("/data/" + lookup.field() + "/id").isMissingNode()).isTrue();
  }

  @ParameterizedTest
  @EnumSource(Lookup.class)
  @DisplayName("Should answer as for an unknown id when the title has no rating")
  void shouldAnswerAsForUnknownIdWhenTitleHasNoRating(Lookup lookup) throws Exception {
    assertSameAnswer(
        ask(kid, lookup.of(unratedTitles.get(lookup))), ask(kid, lookup.of(UUID.randomUUID())));
  }

  @ParameterizedTest
  @EnumSource(Lookup.class)
  @DisplayName("Should answer as for an unknown id when the Household's rating region is blank")
  void shouldAnswerAsForUnknownIdWhenHouseholdRatingRegionIsBlank(Lookup lookup) throws Exception {
    storeRatingRegion(" ");

    assertSameAnswer(
        ask(kid, lookup.of(pgTitles.get(lookup))), ask(kid, lookup.of(UUID.randomUUID())));
  }

  @ParameterizedTest
  @EnumSource(Lookup.class)
  @DisplayName("Should return every title when the Profile has no Content Ceiling")
  void shouldReturnEveryTitleWhenProfileHasNoContentCeiling(Lookup lookup) throws Exception {
    for (var titles : List.of(pgTitles, pg13Titles, unratedTitles)) {
      var answer = json(ask(adult, lookup.of(titles.get(lookup))));

      assertThat(answer.at("/data/" + lookup.field() + "/id").asString())
          .isEqualTo(titles.get(lookup).toString());
    }
  }

  @Test
  @DisplayName("Should hide a title from the next request when the Kid's ceiling is lowered")
  void shouldHideTitleFromNextRequestWhenKidsCeilingIsLowered() throws Exception {
    var movieQuery = Lookup.MOVIE.of(pgTitles.get(Lookup.MOVIE));
    assertThat(json(ask(kid, movieQuery)).at("/data/movie/title").asString()).isEqualTo("Movie");

    storeCeiling(9);

    assertThat(json(ask(kid, movieQuery)).at("/data/movie").isNull()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mutation { markWatched(input: {itemId: \"%s\"}) { item { __typename }"
            + " userErrors { __typename ... on InputMutationError { message inputPath } } } }",
        "mutation { markUnwatched(input: {itemId: \"%s\"}) { item { __typename }"
            + " userErrors { __typename ... on InputMutationError { message inputPath } } } }",
        "mutation { setLanguageOverride(input: {itemId: \"%s\", audioLanguage: JA}) {"
            + " item { __typename }"
            + " userErrors { __typename ... on InputMutationError { message inputPath } } } }",
        "mutation { clearLanguageOverride(input: {itemId: \"%s\"}) { item { __typename }"
            + " userErrors { __typename ... on InputMutationError { message inputPath } } } }"
      })
  @DisplayName("Should refuse a change as for an unknown id when the title is hidden")
  void shouldRefuseChangeAsForUnknownIdWhenTitleIsHidden(String mutation) throws Exception {
    var unknown = ask(kid, mutation.formatted(UUID.randomUUID()));
    assertThat(unknown.getContentAsString()).contains("ItemNotFoundError");

    for (var lookup : List.of(Lookup.MOVIE, Lookup.SERIES, Lookup.SEASON, Lookup.EPISODE)) {
      assertSameAnswer(ask(kid, mutation.formatted(pg13Titles.get(lookup))), unknown);
    }

    assertThat(watchHistoryRepository.findAll())
        .extracting(WatchHistory::getProfileId)
        .doesNotContain(kid.profile().getId());
  }

  @ParameterizedTest
  @EnumSource(
      value = ImageEntityType.class,
      names = {"MOVIE", "SERIES", "SEASON", "EPISODE"})
  @DisplayName("Should serve only the images of visible titles when the Profile is restricted")
  void shouldServeOnlyImagesOfVisibleTitlesWhenProfileIsRestricted(ImageEntityType type)
      throws Exception {
    var lookup = Lookup.valueOf(type.name());
    var visible = storeImage(pgTitles.get(lookup), type);
    var hidden = storeImage(pg13Titles.get(lookup), type);

    assertThat(image(kid, visible.getId()).getContentAsByteArray()).isEqualTo(JPEG);
    assertThat(image(adult, hidden.getId()).getContentAsByteArray()).isEqualTo(JPEG);
    assertThat(image(kid, hidden.getId()).getStatus()).isEqualTo(404);
    assertSameAnswer(image(kid, hidden.getId()), image(kid, UUID.randomUUID()));
  }

  @ParameterizedTest
  @EnumSource(
      value = ImageEntityType.class,
      names = {"PERSON", "COMPANY"})
  @DisplayName("Should serve an image when it shows a person or a company")
  void shouldServeImageWhenItShowsPersonOrCompany(ImageEntityType type) throws Exception {
    var portrait = storeImage(storePersonOrCompany(type), type);

    assertThat(image(kid, portrait.getId()).getContentAsByteArray()).isEqualTo(JPEG);
  }

  private MockHttpServletResponse ask(TestIdentity viewer, String document) throws Exception {
    return mockMvc
        .perform(graphqlRequest(authTestSupport.profileBearer(viewer), document))
        .andReturn()
        .getResponse();
  }

  private MockHttpServletResponse image(TestIdentity viewer, UUID imageId) throws Exception {
    return mockMvc
        .perform(
            get("/api/images/{imageId}", imageId)
                .with(bearer(authTestSupport.profileBearer(viewer))))
        .andReturn()
        .getResponse();
  }

  private JsonNode json(MockHttpServletResponse response) throws Exception {
    return objectMapper.readTree(response.getContentAsString());
  }

  private static void assertSameAnswer(
      MockHttpServletResponse hidden, MockHttpServletResponse unknown) throws Exception {
    assertThat(hidden.getStatus()).isEqualTo(unknown.getStatus());
    assertThat(headersOf(hidden)).isEqualTo(headersOf(unknown));
    assertThat(hidden.getContentAsString()).isEqualTo(unknown.getContentAsString());
  }

  /** The headers without the cookie that carries a new CSRF token on every answer. */
  private static Map<String, List<String>> headersOf(MockHttpServletResponse response) {
    return response.getHeaderNames().stream()
        .filter(name -> !name.equals(HttpHeaders.SET_COOKIE))
        .collect(Collectors.toMap(name -> name, response::getHeaders));
  }

  private Map<Lookup, UUID> storeTitles(String movieRating, String seriesRating) {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movieRepository.saveAndFlush(
            Movie.builder()
                .title("Movie")
                .contentRating(usRating(movieRating))
                .library(library)
                .build());
    var series =
        seriesRepository.saveAndFlush(
            Series.builder()
                .title("Series")
                .contentRating(usRating(seriesRating))
                .library(library)
                .build());
    var season =
        seasonRepository.saveAndFlush(
            Season.builder()
                .title("Season 1")
                .seasonNumber(1)
                .series(series)
                .library(library)
                .build());
    var episode =
        episodeRepository.saveAndFlush(
            Episode.builder()
                .title("Episode 1")
                .episodeNumber(1)
                .season(season)
                .library(library)
                .build());
    var rating =
        ratingRepository.saveAndFlush(
            Rating.builder().movie(movie).source("IMDb").value("8.5").build());
    return Map.of(
        Lookup.MOVIE, movie.getId(),
        Lookup.SERIES, series.getId(),
        Lookup.SEASON, season.getId(),
        Lookup.EPISODE, episode.getId(),
        Lookup.RATING, rating.getId());
  }

  private static ContentRating usRating(String value) {
    return value == null ? null : new ContentRating("MPAA", value, "US");
  }

  private UUID storePersonOrCompany(ImageEntityType type) {
    if (type == ImageEntityType.PERSON) {
      return personRepository
          .saveAndFlush(
              Person.builder().name("Person").sourceId(UUID.randomUUID().toString()).build())
          .getId();
    }

    return companyRepository
        .saveAndFlush(
            Company.builder().name("Company").sourceId(UUID.randomUUID().toString()).build())
        .getId();
  }

  private Image storeImage(UUID entityId, ImageEntityType type) throws Exception {
    var path = "restricted-lookup/" + UUID.randomUUID() + ".jpg";
    var file = fileSystem.getPath(imageProperties.storagePath()).resolve(path);
    Files.createDirectories(file.getParent());
    Files.write(file, JPEG);
    return imageRepository.saveAndFlush(imageBuilder(entityId).entityType(type).path(path).build());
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
