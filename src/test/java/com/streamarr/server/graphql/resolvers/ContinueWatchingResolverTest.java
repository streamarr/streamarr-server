package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.JsonPath;
import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.fakes.FakeAuthorizationDecider;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.OrderedEdge;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.watchprogress.ContinueWatchingService;
import com.streamarr.server.support.security.TestIdentityConstants;
import com.streamarr.server.support.security.WithProfileContext;
import graphql.ExecutionResult;
import graphql.schema.DataFetchingEnvironment;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;

@EnableDgsTest
@WithProfileContext
@SpringBootTest(
    classes = {
      ContinueWatchingResolver.class,
      PaginationService.class,
      PositionCursorCodec.class,
      RelayConnectionAdapter.class,
      JacksonAutoConfiguration.class,
      SecurityContextAuthorizationService.class,
      FakeAuthorizationDecider.class,
      ContinueWatchingResolverTest.OneWatchStateChange.class
    })
@Tag("UnitTest")
@DisplayName("Continue Watching Resolver Tests")
class ContinueWatchingResolverTest {

  private static final UUID PROFILE_ID = TestIdentityConstants.PROFILE_ID;

  @Autowired private DgsQueryExecutor dgsQueryExecutor;
  @MockitoBean private ContinueWatchingService continueWatchingService;
  @MockitoBean private UserAccountRepository userAccountRepository;

  private ListPage<BaseCollectable<?>> page(BaseCollectable<?> item) {
    var position =
        new Position(new SortValue.OfInstant(Instant.parse("2026-10-19T15:07:00Z")), item.getId());
    return new ListPage<>(List.of(new Row<>(item, position)), false, false);
  }

  @Nested
  @DisplayName("continueWatching query")
  class ContinueWatchingQueryTests {

    @Test
    @DisplayName("Should delegate to service with first parameter")
    void shouldDelegateToServiceWithFirstParameter() {
      var movie = Movie.builder().title("Test Movie").titleSort("Test Movie").build();
      movie.setId(UUID.randomUUID());

      when(continueWatchingService.getPage(PROFILE_ID, firstRows(10))).thenReturn(page(movie));

      List<String> titles =
          dgsQueryExecutor.executeAndExtractJsonPath(
              "{ continueWatching(first: 10) { edges { node { ... on Movie { title } } } } }",
              "data.continueWatching.edges[*].node.title");

      assertThat(titles).containsExactly("Test Movie");
    }

    @ParameterizedTest(name = "Should request {1} rows when continueWatching takes ({0})")
    @CsvSource(
        delimiter = '|',
        textBlock =
            """
            ''          | 20
            first: null | 20
            first: 5    | 5
            first: 0    | 0
            """)
    @DisplayName("Should request the default size only when continueWatching names no first")
    void shouldRequestTheDefaultSizeOnlyWhenContinueWatchingNamesNoFirst(String sizes, int rows) {
      var movie = Movie.builder().title("Test Movie").titleSort("Test Movie").build();
      movie.setId(UUID.randomUUID());
      when(continueWatchingService.getPage(PROFILE_ID, firstRows(rows))).thenReturn(page(movie));
      var arguments = sizes.isEmpty() ? "" : "(" + sizes + ")";

      var result =
          dgsQueryExecutor.execute(
              "{ continueWatching%s { edges { node { ... on Movie { title } } } } }"
                  .formatted(arguments));

      assertThat(result.getErrors()).isEmpty();
      assertThat(
              JsonPath.<List<String>>read(
                  result.toSpecification(), "$.data.continueWatching.edges[*].node.title"))
          .containsExactly("Test Movie");
    }

    @Test
    @DisplayName("Should return empty list when no items in progress")
    void shouldReturnEmptyListWhenNoItemsInProgress() {
      when(continueWatchingService.getPage(PROFILE_ID, firstRows(20)))
          .thenReturn(new ListPage<>(List.of(), false, false));

      List<Object> results =
          dgsQueryExecutor.executeAndExtractJsonPath(
              "{ continueWatching(first: 20) { edges { node { ... on Movie { title } } } } }",
              "data.continueWatching.edges");

      assertThat(results).isEmpty();
    }

    @Test
    @DisplayName("Should resolve Movie type in union")
    void shouldResolveMovieTypeInUnion() {
      var movie = Movie.builder().title("Movie Item").titleSort("Movie Item").build();
      movie.setId(UUID.randomUUID());

      when(continueWatchingService.getPage(PROFILE_ID, firstRows(20))).thenReturn(page(movie));

      String typename =
          dgsQueryExecutor.executeAndExtractJsonPath(
              "{ continueWatching(first: 20) { edges { node { __typename } } } }",
              "data.continueWatching.edges[0].node.__typename");

      assertThat(typename).isEqualTo("Movie");
    }

    @Test
    @DisplayName("Should resolve Episode type in union")
    void shouldResolveEpisodeTypeInUnion() {
      var episode = Episode.builder().title("Episode Item").episodeNumber(1).build();
      episode.setId(UUID.randomUUID());

      when(continueWatchingService.getPage(PROFILE_ID, firstRows(20))).thenReturn(page(episode));

      String typename =
          dgsQueryExecutor.executeAndExtractJsonPath(
              "{ continueWatching(first: 20) { edges { node { __typename } } } }",
              "data.continueWatching.edges[0].node.__typename");

      assertThat(typename).isEqualTo("Episode");
    }

    @Test
    @DisplayName("Should return error when first is negative")
    void shouldReturnErrorWhenFirstIsNegative() {
      var result =
          dgsQueryExecutor.execute(
              "{ continueWatching(first: -1) { edges { node { ... on Movie { title } } } } }");

      assertThat(result.getErrors()).isNotEmpty();
      assertThat(result.getErrors().getFirst().getMessage()).contains("first must not be negative");
    }
  }

  /** Delivers one change that touches three movies, one of which has an unreadable order key. */
  @DgsComponent
  static class OneWatchStateChange {

    private static final Movie STAYS = movie("Stays");
    private static final Movie LEAVES = movie("Leaves");
    private static final Movie UNREADABLE = movie("Unreadable");
    private static final Set<UUID> TOUCHED =
        Set.of(STAYS.getId(), LEAVES.getId(), UNREADABLE.getId());

    @DgsSubscription
    public Publisher<WatchStateChange> watchStateChanged() {
      return Flux.just(new WatchStateChange(TOUCHED));
    }

    @DgsData(parentType = "ContinueWatchingEdge", field = "orderKey")
    public String orderKey(DataFetchingEnvironment environment) {
      OrderedEdge<Movie> edge = environment.getSource();
      if (edge.node().equals(UNREADABLE)) {
        throw new QueryTimeoutException("Timed out");
      }

      return "key";
    }

    private static Movie movie(String title) {
      var movie = Movie.builder().title(title).titleSort(title).build();
      movie.setId(UUID.randomUUID());
      return movie;
    }

    private static Map<UUID, Row<BaseCollectable<?>>> rowsOf(Movie... listed) {
      return Stream.of(listed)
          .collect(
              Collectors.toMap(
                  Movie::getId,
                  movie ->
                      new Row<>(
                          movie,
                          new Position(
                              new SortValue.OfInstant(Instant.parse("2026-10-19T15:07:00Z")),
                              movie.getId()))));
    }
  }

  @Nested
  @DisplayName("Continue Watching placements of a watch-state change")
  class PlacementTests {

    private static final Map<String, Object> STAYS =
        Map.of(
            "__typename", "ContinueWatchingEdge",
            "orderKey", "key",
            "node", Map.of("id", OneWatchStateChange.STAYS.getId().toString()));

    @Test
    @DisplayName("Should place every touched item when one stays in the list and others leave")
    void shouldPlaceEveryTouchedItemWhenOneStaysInTheListAndOthersLeave() {
      when(continueWatchingService.findMatchingItems(PROFILE_ID, OneWatchStateChange.TOUCHED))
          .thenReturn(OneWatchStateChange.rowsOf(OneWatchStateChange.STAYS));

      var change = deliveredChange();

      assertThat(change.getErrors()).isEmpty();
      assertThat(placementsIn(change))
          .containsExactlyInAnyOrder(
              STAYS, removed(OneWatchStateChange.LEAVES), removed(OneWatchStateChange.UNREADABLE));
    }

    @Test
    @DisplayName("Should send null with an error when the list cannot be read")
    void shouldSendNullWithAnErrorWhenTheListCannotBeRead() {
      when(continueWatchingService.findMatchingItems(PROFILE_ID, OneWatchStateChange.TOUCHED))
          .thenThrow(new QueryTimeoutException("Timed out"));

      var change = deliveredChange();

      assertThat(change.getErrors())
          .singleElement()
          .satisfies(error ->
              assertThat(error.getPath()).containsExactly("watchStateChanged", "continueWatching"));
      assertThat(placementsIn(change)).isNull();
    }

    @Test
    @DisplayName("Should leave only one placement null when its order key cannot be read")
    void shouldLeaveOnlyOnePlacementNullWhenItsOrderKeyCannotBeRead() {
      when(continueWatchingService.findMatchingItems(PROFILE_ID, OneWatchStateChange.TOUCHED))
          .thenReturn(
              OneWatchStateChange.rowsOf(
                  OneWatchStateChange.STAYS, OneWatchStateChange.UNREADABLE));

      var change = deliveredChange();

      var placements = placementsIn(change);
      assertThat(placements)
          .containsExactlyInAnyOrder(STAYS, removed(OneWatchStateChange.LEAVES), null);
      assertThat(change.getErrors())
          .isNotEmpty()
          .allSatisfy(error ->
              assertThat(error.getPath())
                  .containsExactly(
                      "watchStateChanged",
                      "continueWatching",
                      placements.indexOf(null),
                      "orderKey"));
    }

    private ExecutionResult deliveredChange() {
      var opened =
          dgsQueryExecutor.execute(
              """
              subscription {
                watchStateChanged {
                  continueWatching {
                    __typename
                    ... on ContinueWatchingEdge { orderKey node { ... on Movie { id } } }
                    ... on RemovedFromList { nodeId }
                  }
                }
              }
              """);
      assertThat(opened.getErrors()).isEmpty();
      Publisher<ExecutionResult> changes = opened.getData();
      return Flux.from(changes).single().block(Duration.ofSeconds(5));
    }

    private static List<Map<String, Object>> placementsIn(ExecutionResult change) {
      return change
          .<Map<String, Map<String, List<Map<String, Object>>>>>getData()
          .get("watchStateChanged")
          .get("continueWatching");
    }

    private static Map<String, Object> removed(Movie movie) {
      return Map.of("__typename", "RemovedFromList", "nodeId", movie.getId().toString());
    }
  }

  @Nested
  @DisplayName("Type Resolver")
  class TypeResolverTests {

    @Test
    @DisplayName("Should throw when media type is unsupported")
    void shouldThrowWhenMediaTypeIsUnsupported() {
      var resolver =
          new ContinueWatchingResolver(
              mock(ContinueWatchingService.class),
              new SecurityContextAuthorizationService(
                  new FakeAuthorizationDecider(), new FakeUserAccountRepository()),
              new PaginationService(),
              mock(RelayConnectionAdapter.class),
              mock(PositionCursorCodec.class));
      var unsupported = new Object();

      assertThatThrownBy(() -> resolver.resolveContinueWatchingMedia(unsupported))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Unknown continue watching media type");
    }
  }
}
