package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.RecentlyAddedService;
import com.streamarr.server.services.pagination.PaginationService;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.transaction.CannotCreateTransactionException;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@EnableDgsTest
@SpringBootTest(
    classes = {
      RecentlyAddedResolver.class,
      PaginationService.class,
      RelayConnectionAdapter.class,
      PositionCursorCodec.class,
      JacksonAutoConfiguration.class,
      StreamarrDataFetcherExceptionHandler.class
    })
@DisplayName("Recently Added Resolver Tests")
class RecentlyAddedResolverTest {

  private static final UnreliableMovies MOVIES = new UnreliableMovies();
  private static final FakeLibraryRepository LIBRARIES = new FakeLibraryRepository();
  private static final FakeAuthorizationService AUTHORIZATION =
      new FakeAuthorizationService(profileScopedBuilder().build());

  @TestBean private AuthorizationService authorization;
  @TestBean private RecentlyAddedService shelf;
  @TestBean private LibraryContentsService contents;
  @TestBean private LibraryContentsBroadcasters broadcasters;

  @Autowired private DgsQueryExecutor graphQl;

  static AuthorizationService authorization() {
    return AUTHORIZATION;
  }

  static RecentlyAddedService shelf() {
    return RecentlyAddedService.builder()
        .libraries(LIBRARIES)
        .movies(MOVIES)
        .authorization(AUTHORIZATION)
        .build();
  }

  static LibraryContentsService contents() {
    return LibraryContentsService.builder()
        .libraries(LIBRARIES)
        .authorization(AUTHORIZATION)
        .build();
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

  static Stream<RuntimeException> databaseFailures() {
    return Stream.of(
        new DataAccessResourceFailureException("The database closed the connection"),
        new CannotCreateTransactionException("No connection is free"));
  }

  @ParameterizedTest
  @MethodSource("databaseFailures")
  @DisplayName("Should deliver the next change when the database fails during a change")
  void shouldDeliverTheNextChangeWhenTheDatabaseFailsDuringAChange(RuntimeException failure) {
    var library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie = playableMovie(library);
    var delivered = new CopyOnWriteArrayList<ExecutionResult>();
    var endings = new CopyOnWriteArrayList<String>();
    var opened =
        graphQl.execute(
            """
            subscription {
              recentlyAddedMediaChanged(libraryId: "%s") {
                itemId
                media { id }
                edge { node { id } }
              }
            }
            """
                .formatted(library.getId()));
    assertThat(opened.getErrors()).isEmpty();
    var operation =
        Flux.from(opened.<Publisher<ExecutionResult>>getData())
            .subscribe(
                delivered::add,
                error -> endings.add(error.toString()),
                () -> endings.add("completed"));

    try {
      MOVIES.nextFailure = failure;
      announceChange(library, movie);
      announceChange(library, movie);
    } finally {
      operation.dispose();
    }

    assertThat(endings).isEmpty();
    assertThat(delivered).hasSize(2);
    var id = movie.getId().toString();
    var failed = delivered.getFirst();
    assertThat(failed.getErrors())
        .extracting(error -> error.getPath().getLast())
        .containsExactlyInAnyOrder("media", "edge");
    assertThat(changeIn(failed)).containsEntry("itemId", id).containsEntry("edge", null);
    var current = delivered.getLast();
    assertThat(current.getErrors()).isEmpty();
    assertThat(changeIn(current))
        .containsEntry("media", Map.of("id", id))
        .containsEntry("edge", Map.of("node", Map.of("id", id)));
  }

  private static Movie playableMovie(Library library) {
    var movie =
        Movie.builder()
            .id(UUID.randomUUID())
            .library(library)
            .title("Sunrise")
            .titleSort("Sunrise")
            .addedAt(Instant.parse("2018-01-01T00:00:00Z"))
            .build();
    movie.addFile(MediaFile.builder().filepathUri("file:///Sunrise.mkv").build());
    return MOVIES.save(movie);
  }

  private void announceChange(Library library, Movie movie) {
    broadcasters
        .getRecentlyAddedMediaChanges()
        .broadcast(
            library.getId(), new RecentlyAddedMediaChangedEvent(library.getId(), movie.getId()));
  }

  private static Map<String, Object> changeIn(ExecutionResult result) {
    return result.<Map<String, Map<String, Object>>>getData().get("recentlyAddedMediaChanged");
  }

  private static final class UnreliableMovies extends FakeMovieRepository {
    private RuntimeException nextFailure;

    @Override
    public Optional<Row<Movie>> rowInLibrary(UUID id, MediaFilter filter) {
      if (nextFailure == null) {
        return super.rowInLibrary(id, filter);
      }

      var failure = nextFailure;
      nextFailure = null;
      throw failure;
    }
  }
}
