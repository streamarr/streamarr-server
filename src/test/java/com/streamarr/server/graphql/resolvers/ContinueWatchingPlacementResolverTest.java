package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.fakes.FakeAuthorizationDecider;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.OrderedEdge;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.repositories.auth.ContentVisibilityFactsRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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
      ContinueWatchingPlacementResolverTest.OneChange.class,
      PaginationService.class,
      PositionCursorCodec.class,
      RelayConnectionAdapter.class,
      JacksonAutoConfiguration.class,
      SecurityContextAuthorizationService.class,
      FakeAuthorizationDecider.class
    })
@Tag("UnitTest")
@DisplayName("Continue Watching Placement Resolver Tests")
class ContinueWatchingPlacementResolverTest {

  private static final UUID PROFILE_ID = TestIdentityConstants.PROFILE_ID;

  private static final Map<String, Object> STAYS =
      Map.of(
          "__typename", "ContinueWatchingEdge",
          "orderKey", "key",
          "node", Map.of("id", OneChange.STAYS.getId().toString()));

  @Autowired private DgsQueryExecutor dgsQueryExecutor;
  @MockitoBean private ContinueWatchingService continueWatchingService;
  @MockitoBean private UserAccountRepository userAccountRepository;
  @MockitoBean private ContentVisibilityFactsRepository contentVisibilityFactsRepository;

  @Test
  @DisplayName("Should place every touched item when one stays in the list and others leave")
  void shouldPlaceEveryTouchedItemWhenOneStaysInTheListAndOthersLeave() {
    when(continueWatchingService.findMatchingItems(any(), eq(OneChange.TOUCHED)))
        .thenReturn(OneChange.rowsOf(OneChange.STAYS));

    var change = deliveredChange();

    assertThat(change.getErrors()).isEmpty();
    assertThat(placementsIn(change))
        .containsExactlyInAnyOrder(STAYS, removed(OneChange.LEAVES), removed(OneChange.UNREADABLE));
  }

  @Test
  @DisplayName("Should send null with an error when the list cannot be read")
  void shouldSendNullWithAnErrorWhenTheListCannotBeRead() {
    when(continueWatchingService.findMatchingItems(any(), eq(OneChange.TOUCHED)))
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
    when(continueWatchingService.findMatchingItems(any(), eq(OneChange.TOUCHED)))
        .thenReturn(OneChange.rowsOf(OneChange.STAYS, OneChange.UNREADABLE));

    var change = deliveredChange();

    var placements = placementsIn(change);
    assertThat(placements).containsExactlyInAnyOrder(STAYS, removed(OneChange.LEAVES), null);
    assertThat(change.getErrors())
        .isNotEmpty()
        .allSatisfy(error ->
            assertThat(error.getPath())
                .containsExactly(
                    "watchStateChanged", "continueWatching", placements.indexOf(null), "orderKey"));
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

  /** Delivers one change that touches three movies, one of which has an unreadable order key. */
  @DgsComponent
  static class OneChange {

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
}
