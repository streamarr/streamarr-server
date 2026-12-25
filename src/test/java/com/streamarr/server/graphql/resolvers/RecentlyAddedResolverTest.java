package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;
import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.THROWABLE;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Decision.FailureCause;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.RecentlyAddedService;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.reactivestreams.Publisher;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Signal;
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
  private static final FakeTransactionManager TRANSACTIONS = new FakeTransactionManager();
  private static final FakeLibraryRepository LIBRARIES = new FakeLibraryRepository();
  private static final FakeAuthorizationService AUTHORIZATION =
      new FakeAuthorizationService(profileScopedBuilder().build());

  @TestBean private AuthorizationService authorization;
  @TestBean private RecentlyAddedService shelf;
  @TestBean private LibraryContentsService contents;
  @TestBean private TitleVisibilityService titleVisibility;
  @TestBean private LibraryContentsBroadcasters broadcasters;

  @Autowired private DgsQueryExecutor graphQl;

  static AuthorizationService authorization() {
    return AUTHORIZATION;
  }

  static RecentlyAddedService shelf() {
    var shelf =
        RecentlyAddedService.builder()
            .libraries(LIBRARIES)
            .movies(MOVIES)
            .authorization(AUTHORIZATION)
            .build();
    var transactional = new ProxyFactory(shelf);
    transactional.setProxyTargetClass(true);
    transactional.addAdvice(
        new TransactionInterceptor(
            (TransactionManager) TRANSACTIONS, new AnnotationTransactionAttributeSource()));
    return (RecentlyAddedService) transactional.getProxy();
  }

  static LibraryContentsService contents() {
    return LibraryContentsService.builder()
        .libraries(LIBRARIES)
        .authorization(AUTHORIZATION)
        .build();
  }

  static TitleVisibilityService titleVisibility() {
    return everyTitleVisible();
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
    TRANSACTIONS.failNextBeginWith(null);
    MOVIES.nextFailure = null;
  }

  static Stream<Named<Runnable>> databaseFailures() {
    return Stream.of(
        named(
            "the database closes the connection",
            () -> MOVIES.nextFailure = new DataAccessResourceFailureException("Closed")),
        named("no connection is free", RecentlyAddedResolverTest::useEveryConnection));
  }

  private static void useEveryConnection() {
    TRANSACTIONS.failNextBeginWith(new CannotCreateTransactionException("No connection is free"));
  }

  @ParameterizedTest
  @MethodSource("databaseFailures")
  @DisplayName("Should deliver the next change when the database fails during a change")
  void shouldDeliverTheNextChangeWhenTheDatabaseFailsDuringAChange(Runnable failDatabase) {
    var library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie = playableMovie(library);

    try (var subscriber = subscribe(library)) {
      failDatabase.run();
      announceChange(library, movie);
      announceChange(library, movie);

      assertThat(subscriber.endings).isEmpty();
      assertThat(subscriber.delivered).hasSize(2);
      var id = movie.getId().toString();
      var failed = subscriber.delivered.getFirst();
      assertThat(failed.getErrors())
          .extracting(error -> error.getPath().getLast())
          .containsExactly("placement");
      assertThat(changeIn(failed)).containsEntry("placement", null);
      var current = subscriber.delivered.getLast();
      assertThat(current.getErrors()).isEmpty();
      assertThat(changeIn(current))
          .containsEntry(
              "placement", Map.of("__typename", "RecentlyAddedEdge", "node", Map.of("id", id)));
    }
  }

  @Test
  @DisplayName("Should remove a movie from the list when its last file is gone")
  void shouldRemoveAMovieFromTheListWhenItsLastFileIsGone() {
    var library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie = playableMovie(library);

    try (var subscriber = subscribe(library)) {
      movie.getFiles().clear();
      MOVIES.save(movie);
      announceChange(library, movie);

      assertThat(subscriber.delivered)
          .singleElement()
          .satisfies(change -> {
            assertThat(change.getErrors()).isEmpty();
            assertThat(changeIn(change))
                .containsEntry(
                    "placement",
                    Map.of("__typename", "RemovedFromList", "nodeId", movie.getId().toString()));
          });
    }
  }

  static Stream<Arguments> lostAccess() {
    return Stream.of(
        arguments(
            named("a refusal", (Runnable) AUTHORIZATION::denyAll), AccessDeniedException.class),
        arguments(
            named(
                "no decision",
                (Runnable) () -> AUTHORIZATION.failWith(FailureCause.ENGINE_FAILURE)),
            AuthorizationUnavailableException.class));
  }

  @ParameterizedTest
  @MethodSource("lostAccess")
  @DisplayName(
      "Should end without delivering a change when access ends while no connection is free")
  void shouldEndWithoutDeliveringAChangeWhenAccessEndsWhileNoConnectionIsFree(
      Runnable loseAccess, Class<? extends Throwable> cause) {
    var library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
    var movie = playableMovie(library);

    try (var subscriber = subscribe(library)) {
      loseAccess.run();
      useEveryConnection();
      announceChange(library, movie);

      assertThat(subscriber.delivered).isEmpty();
      assertThat(subscriber.endings)
          .singleElement()
          .extracting(Signal::getThrowable, as(THROWABLE))
          .hasCauseInstanceOf(cause);
    }
  }

  private Subscriber subscribe(Library library) {
    var opened =
        graphQl.execute(
            """
            subscription {
              recentlyAddedMediaChanged(libraryId: "%s") {
                placement {
                  __typename
                  ... on RecentlyAddedEdge { node { id } }
                  ... on RemovedFromList { nodeId }
                }
              }
            }
            """
                .formatted(library.getId()));
    assertThat(opened.getErrors()).isEmpty();
    return new Subscriber(opened.getData());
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

  private static final class Subscriber implements AutoCloseable {
    private final List<ExecutionResult> delivered = new CopyOnWriteArrayList<>();
    private final List<Signal<?>> endings = new CopyOnWriteArrayList<>();
    private final Disposable operation;

    private Subscriber(Publisher<ExecutionResult> changes) {
      operation =
          Flux.from(changes)
              .subscribe(
                  delivered::add,
                  error -> endings.add(Signal.error(error)),
                  () -> endings.add(Signal.complete()));
    }

    @Override
    public void close() {
      operation.dispose();
    }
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
