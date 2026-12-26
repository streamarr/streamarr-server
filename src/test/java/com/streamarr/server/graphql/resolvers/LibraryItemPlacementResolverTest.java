package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.LibraryCountsService;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.convention.TestBean;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@EnableDgsTest
@SpringBootTest(
    classes = {
      LibraryContentsSubscriptionResolver.class,
      RelayConnectionAdapter.class,
      PositionCursorCodec.class,
      JacksonAutoConfiguration.class,
      StreamarrDataFetcherExceptionHandler.class
    })
@DisplayName("Library Item Placement Resolver Tests")
class LibraryItemPlacementResolverTest {

  private static final UnreliableMovies MOVIES = new UnreliableMovies();
  private static final FakeLibraryRepository LIBRARIES = new FakeLibraryRepository();
  private static final FakeAuthorizationService AUTHORIZATION =
      new FakeAuthorizationService(profileScopedBuilder().build());

  @TestBean private AuthorizationService authorization;
  @TestBean private LibraryContentsService contents;
  @TestBean private LibraryCountsService counts;
  @TestBean private LibraryContentsBroadcasters broadcasters;

  @Autowired private DgsQueryExecutor graphQl;

  static AuthorizationService authorization() {
    return AUTHORIZATION;
  }

  static LibraryContentsService contents() {
    return LibraryContentsService.builder()
        .libraries(LIBRARIES)
        .movies(MOVIES)
        .authorization(AUTHORIZATION)
        .titleVisibility(everyTitleVisible())
        .build();
  }

  static LibraryCountsService counts() {
    return new LibraryCountsService(null, null, AUTHORIZATION);
  }

  static LibraryContentsBroadcasters broadcasters() {
    var settings =
        Map.of(
            "graphql.subscriptions.operation-buffer", "2",
            "graphql.subscriptions.max-operations-per-connection", "10",
            "graphql.subscriptions.connection-send-buffer", "64KB",
            "graphql.subscriptions.delivery-fetch-timeout", "5s");
    return new LibraryContentsBroadcasters(
        new SimpleMeterRegistry(),
        Schedulers.immediate(),
        new Binder(new MapConfigurationPropertySource(settings))
            .bindOrCreate("graphql.subscriptions", SubscriptionProperties.class));
  }

  @BeforeEach
  void resetSharedState() {
    AUTHORIZATION.allowAll();
    MOVIES.nextFailure = null;
  }

  @Test
  @DisplayName(
      "Should send a null placement with an error, then the next change, when a placement cannot"
          + " be read")
  void shouldSendANullPlacementWithAnErrorThenTheNextChangeWhenAPlacementCannotBeRead() {
    var library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie = saveMovie(library);
    var id = movie.getId().toString();
    var delivered = subscribe(library);

    MOVIES.nextFailure = new QueryTimeoutException("Timed out");
    announceUpdate(library, movie.getId());

    var failed = delivered.take();
    assertThat(failed.getErrors())
        .singleElement()
        .satisfies(error ->
            assertThat(error.getPath()).containsExactly("libraryItemUpdated", "placement"));
    assertThat(changeIn(failed))
        .containsEntry("item", Map.of("id", id))
        .containsEntry("placement", null);

    announceUpdate(library, movie.getId());

    var current = delivered.take();
    assertThat(current.getErrors()).isEmpty();
    assertThat(changeIn(current))
        .containsEntry("placement", Map.of("__typename", "MediaEdge", "node", Map.of("id", id)));
  }

  @Test
  @DisplayName("Should send no item and remove it from the list when it is deleted before delivery")
  void shouldSendNoItemAndRemoveItFromTheListWhenItIsDeletedBeforeDelivery() {
    var library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie = saveMovie(library);
    var delivered = subscribe(library);

    MOVIES.delete(movie);
    announceUpdate(library, movie.getId());

    var change = delivered.take();
    assertThat(change.getErrors()).isEmpty();
    assertThat(changeIn(change))
        .containsEntry("item", null)
        .containsEntry(
            "placement",
            Map.of("__typename", "RemovedFromList", "nodeId", movie.getId().toString()));
  }

  private RecordingSubscriber<ExecutionResult> subscribe(Library library) {
    var opened =
        graphQl.execute(
            """
            subscription {
              libraryItemUpdated(libraryId: "%s") {
                item { ... on Movie { id } }
                placement {
                  __typename
                  ... on MediaEdge { node { ... on Movie { id } } }
                  ... on RemovedFromList { nodeId }
                }
              }
            }
            """
                .formatted(library.getId()));
    assertThat(opened.getErrors()).isEmpty();
    var delivered = new RecordingSubscriber<ExecutionResult>(Long.MAX_VALUE);
    opened.<Publisher<ExecutionResult>>getData().subscribe(delivered);
    return delivered;
  }

  private static Movie saveMovie(Library library) {
    return MOVIES.save(
        Movie.builder()
            .id(UUID.randomUUID())
            .library(library)
            .title("Sunrise")
            .titleSort("Sunrise")
            .build());
  }

  private void announceUpdate(Library library, UUID movieId) {
    broadcasters
        .getUpdates()
        .broadcast(
            library.getId(),
            LibraryItemUpdatedEvent.builder()
                .audience(LibraryItemAudience.everyProfile())
                .libraryId(library.getId())
                .itemId(movieId)
                .kind(MediaType.MOVIE)
                .build());
  }

  private static Map<String, Object> changeIn(ExecutionResult result) {
    return result.<Map<String, Map<String, Object>>>getData().get("libraryItemUpdated");
  }

  private static final class UnreliableMovies extends FakeMovieRepository {
    private RuntimeException nextFailure;

    @Override
    public Optional<Row<Movie>> rowInLibrary(UUID id, VisibleItems items) {
      if (nextFailure == null) {
        return super.rowInLibrary(id, items);
      }

      var failure = nextFailure;
      nextFailure = null;
      throw failure;
    }
  }
}
