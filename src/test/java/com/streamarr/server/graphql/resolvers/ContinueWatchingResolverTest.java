package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.JsonPath;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.fakes.FakeAuthorizationDecider;
import com.streamarr.server.fakes.FakeContentVisibilityFactsRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.repositories.auth.ContentVisibilityFactsRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.watchprogress.ContinueWatchingService;
import com.streamarr.server.support.security.TestIdentityConstants;
import com.streamarr.server.support.security.WithProfileContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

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
      FakeAuthorizationDecider.class
    })
@Tag("UnitTest")
@DisplayName("Continue Watching Resolver Tests")
class ContinueWatchingResolverTest {

  private static final UUID PROFILE_ID = TestIdentityConstants.PROFILE_ID;

  @Autowired private DgsQueryExecutor dgsQueryExecutor;
  @MockitoBean private ContinueWatchingService continueWatchingService;
  @MockitoBean private UserAccountRepository userAccountRepository;
  @MockitoBean private ContentVisibilityFactsRepository contentVisibilityFactsRepository;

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

      when(continueWatchingService.getPage(any(), eq(firstRows(10)))).thenReturn(page(movie));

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
      when(continueWatchingService.getPage(any(), eq(firstRows(rows)))).thenReturn(page(movie));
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
      when(continueWatchingService.getPage(any(), eq(firstRows(20))))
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

      when(continueWatchingService.getPage(any(), eq(firstRows(20)))).thenReturn(page(movie));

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

      when(continueWatchingService.getPage(any(), eq(firstRows(20)))).thenReturn(page(episode));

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
                  new FakeAuthorizationDecider(),
                  new FakeUserAccountRepository(),
                  new FakeContentVisibilityFactsRepository()),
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
