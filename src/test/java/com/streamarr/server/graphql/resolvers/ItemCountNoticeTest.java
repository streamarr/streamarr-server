package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.THROWABLE;

import com.google.common.util.concurrent.Uninterruptibles;
import com.jayway.jsonpath.JsonPath;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeLibraryMetadataRepository;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeVisibleItemCountRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dataloaders.LibraryItemCountDataLoader;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.LibraryCountsService;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.convention.TestBean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Signal;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * A count notice tells a restricted Profile that the titles it sees changed. The server decides
 * that by the ceiling of now, and delivers the counts that it decided on.
 */
@Tag("UnitTest")
@EnableDgsTest
@SpringBootTest(
    classes = {
      LibraryContentsSubscriptionResolver.class,
      LibraryCountsResolver.class,
      LibraryResolver.class,
      LibraryItemCountDataLoader.class,
      StreamarrDataFetcherExceptionHandler.class
    })
@DisplayName("Item Count Notice Tests")
class ItemCountNoticeTest {

  private static final Scheduler DELIVERY = Schedulers.newSingle("delivery", true);
  private static final Duration BOUND = Duration.ofSeconds(5);

  private static final FakeLibraryRepository LIBRARIES = new FakeLibraryRepository();
  private static final FakeLibraryMetadataRepository STORED_COUNTS =
      new FakeLibraryMetadataRepository();
  private static final FakeVisibleItemCountRepository TITLES = new FakeVisibleItemCountRepository();
  private static final FakeAuthorizationService AUTHORIZATION =
      new FakeAuthorizationService(profileScopedBuilder().build()).allowAll();

  @TestBean private AuthorizationService authorization;
  @TestBean private LibraryContentsService contents;
  @TestBean private LibraryCountsService counts;
  @TestBean private LibraryContentsBroadcasters broadcasters;
  @TestBean private RelayConnectionAdapter connections;
  @TestBean private LibraryResolver libraries;

  @Autowired private DgsQueryExecutor graphQl;

  private final Library library = LIBRARIES.save(LibraryFixtureCreator.buildFakeLibrary());
  private final List<ExecutionResult> delivered = new CopyOnWriteArrayList<>();
  private final List<Signal<?>> endings = new CopyOnWriteArrayList<>();

  static AuthorizationService authorization() {
    return AUTHORIZATION;
  }

  static LibraryContentsService contents() {
    return LibraryContentsService.builder()
        .libraries(LIBRARIES)
        .authorization(AUTHORIZATION)
        .build();
  }

  static LibraryCountsService counts() {
    return new LibraryCountsService(STORED_COUNTS, TITLES, AUTHORIZATION);
  }

  static RelayConnectionAdapter connections() {
    return new RelayConnectionAdapter(null);
  }

  static LibraryResolver libraries() {
    return new LibraryResolver(null, AUTHORIZATION, null, null, null, null);
  }

  static LibraryContentsBroadcasters broadcasters() {
    var settings =
        Map.of(
            "graphql.subscriptions.operation-buffer", "8",
            "graphql.subscriptions.max-operations-per-connection", "10",
            "graphql.subscriptions.connection-send-buffer", "64KB",
            "graphql.subscriptions.delivery-fetch-timeout", "5s");
    return new LibraryContentsBroadcasters(
        new SimpleMeterRegistry(),
        DELIVERY,
        new Binder(new MapConfigurationPropertySource(settings))
            .bindOrCreate("graphql.subscriptions", SubscriptionProperties.class));
  }

  @BeforeEach
  void forgetTitles() {
    TITLES.clear();
  }

  @Test
  @DisplayName("Should deliver only when the number of visible titles changed")
  void shouldDeliverOnlyWhenNumberOfVisibleTitlesChanged() {
    storeCeiling(10);
    TITLES.add(AlphabetLetter.A, "PG");
    subscribe();

    TITLES.add(AlphabetLetter.B, "R");
    announce();
    assertThat(deliveredCounts()).isEmpty();

    TITLES.add(AlphabetLetter.C, "G");
    announce();
    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1, "C", 1));
  }

  @Test
  @DisplayName("Should deliver a change of the titles that a raised ceiling shows")
  void shouldDeliverChangeOfTitlesThatRaisedCeilingShows() {
    storeCeiling(0);
    TITLES.add(AlphabetLetter.A, "PG");
    subscribe();

    storeCeiling(10);
    TITLES.removeLast();
    announce();

    assertThat(deliveredCounts()).containsExactly(Map.of());
  }

  @Test
  @DisplayName("Should deliver nothing about a hidden title when the ceiling was lowered before")
  void shouldDeliverNothingAboutHiddenTitleWhenCeilingWasLoweredBefore() {
    storeCeiling(13);
    TITLES.add(AlphabetLetter.A, "PG");
    TITLES.add(AlphabetLetter.B, "PG-13");
    subscribe();

    storeCeiling(10);
    TITLES.add(AlphabetLetter.C, "R");
    announce();

    assertThat(deliveredCounts()).isEmpty();
  }

  @Test
  @DisplayName("Should deliver the counts that it compared when a title is added meanwhile")
  void shouldDeliverCountsThatItComparedWhenTitleIsAddedMeanwhile() {
    storeCeiling(10);
    subscribe();

    TITLES.add(AlphabetLetter.A, "G");
    TITLES.afterNextRead(() -> TITLES.add(AlphabetLetter.A, "G"));
    announce();
    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1));

    TITLES.removeLast();
    announce();
    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1));
  }

  @Test
  @DisplayName("Should deliver a change that was announced before the operation was registered")
  void shouldDeliverChangeThatWasAnnouncedBeforeOperationWasRegistered() {
    storeCeiling(10);
    TITLES.add(AlphabetLetter.A, "PG");
    var notices = open();

    TITLES.add(AlphabetLetter.B, "G");
    announce();
    attachTo(notices);
    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1, "B", 1));

    TITLES.removeLast();
    announce();
    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1, "B", 1), Map.of("A", 1));
    assertThat(endings).isEmpty();
  }

  @Test
  @DisplayName("Should deliver nothing about a hidden title added before the registration")
  void shouldDeliverNothingAboutHiddenTitleAddedBeforeRegistration() {
    storeCeiling(10);
    TITLES.add(AlphabetLetter.A, "PG");
    var notices = open();

    TITLES.add(AlphabetLetter.B, "R");
    announce();
    attachTo(notices);
    assertThat(deliveredCounts()).isEmpty();

    TITLES.add(AlphabetLetter.C, "G");
    announce();
    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1, "C", 1));
  }

  @Test
  @DisplayName(
      "Should deliver a deletion when the title came before the registration and was hidden")
  void shouldDeliverDeletionWhenTitleCameBeforeRegistrationAndWasHidden() {
    storeCeiling(0);
    var notices = open();
    TITLES.add(AlphabetLetter.A, "PG");
    announce();
    attachTo(notices);
    assertThat(deliveredCounts()).isEmpty();

    storeCeiling(10);
    TITLES.removeLast();
    announce();
    assertThat(deliveredCounts()).containsExactly(Map.of());
  }

  @Test
  @DisplayName("Should deliver a deletion when its notice comes while the operation registers")
  void shouldDeliverDeletionWhenItsNoticeComesWhileOperationRegisters() {
    storeCeiling(0);
    var notices = open();
    TITLES.add(AlphabetLetter.A, "PG");

    TITLES.afterNextRead(() -> {
      storeCeiling(10);
      TITLES.removeLast();
      announceDuringTheRegistration();
    });
    attachTo(notices);

    assertThat(deliveredCounts()).containsExactly(Map.of());
  }

  @Test
  @DisplayName("Should deliver a deletion when it follows a visible title within the registration")
  void shouldDeliverDeletionWhenItFollowsVisibleTitleWithinRegistration() {
    storeCeiling(10);
    var notices = open();
    TITLES.add(AlphabetLetter.A, "PG");

    TITLES.afterNextRead(() -> {
      TITLES.removeLast();
      announceDuringTheRegistration();
    });
    attachTo(notices);

    assertThat(deliveredCounts()).containsExactly(Map.of());
  }

  @Test
  @DisplayName(
      "Should deliver an addition once when its notice comes while the operation registers")
  void shouldDeliverAdditionOnceWhenItsNoticeComesWhileOperationRegisters() {
    storeCeiling(10);
    TITLES.add(AlphabetLetter.A, "PG");
    var notices = open();

    TITLES.afterNextRead(() -> {
      TITLES.add(AlphabetLetter.B, "PG");
      announceDuringTheRegistration();
    });
    attachTo(notices);

    assertThat(deliveredCounts()).containsExactly(Map.of("A", 1, "B", 1));
  }

  @Test
  @DisplayName("Should deliver a change of the letters when the total stays the same")
  void shouldDeliverChangeOfLettersWhenTotalStaysTheSame() {
    storeCeiling(10);
    TITLES.add(AlphabetLetter.A, "PG");
    var notices = open();
    TITLES.removeLast();
    TITLES.add(AlphabetLetter.B, "PG");
    attachTo(notices);

    TITLES.removeLast();
    TITLES.add(AlphabetLetter.A, "PG");
    announce();

    assertThat(deliveredCounts()).containsExactly(Map.of("B", 1), Map.of("A", 1));
  }

  @Test
  @DisplayName("Should deliver nothing when only the ceiling was removed before the registration")
  void shouldDeliverNothingWhenOnlyCeilingWasRemovedBeforeRegistration() {
    storeCeiling(10);
    TITLES.add(AlphabetLetter.A, "G");
    TITLES.add(AlphabetLetter.B, "R");
    var notices = open();

    AUTHORIZATION.limitTitlesTo(new Unrestricted());
    attachTo(notices);

    assertThat(delivered).isEmpty();
    assertThat(endings).isEmpty();
  }

  @Test
  @DisplayName("Should deliver every notice with the stored counts when there is no ceiling")
  void shouldDeliverEveryNoticeWithStoredCountsWhenThereIsNoCeiling() {
    AUTHORIZATION.limitTitlesTo(new Unrestricted());
    STORED_COUNTS.save(
        LibraryMetadata.builder()
            .libraryId(library.getId())
            .letter(AlphabetLetter.A)
            .itemCount(7)
            .build());
    subscribe();

    announce();
    announce();

    assertThat(deliveredCounts()).containsExactly(Map.of("A", 7), Map.of("A", 7));
  }

  @Test
  @DisplayName("Should end as when no decision can be made when the counts cannot be read")
  void shouldEndAsWhenNoDecisionCanBeMadeWhenCountsCannotBeRead() {
    storeCeiling(10);
    subscribe();

    TITLES.failWith(new DataAccessResourceFailureException("Closed"));
    announce();

    assertThat(delivered).isEmpty();
    assertThat(endings)
        .singleElement()
        .extracting(Signal::getThrowable, as(THROWABLE))
        .hasCauseInstanceOf(AuthorizationUnavailableException.class);
  }

  private void storeCeiling(int maximumAge) {
    AUTHORIZATION.limitTitlesTo(new RatingCeiling(maximumAge, "US"));
  }

  private void subscribe() {
    attachTo(open());
  }

  private Publisher<ExecutionResult> open() {
    var opened =
        graphQl.execute(
            "subscription { libraryItemCountChanged(libraryId: \"%s\") { itemCount alphabetIndex { letter count } } }"
                .formatted(library.getId()));
    assertThat(opened.getErrors()).isEmpty();
    return opened.getData();
  }

  private void attachTo(Publisher<ExecutionResult> notices) {
    Flux.from(notices)
        .subscribe(
            delivered::add,
            error -> endings.add(Signal.error(error)),
            () -> endings.add(Signal.complete()));
    assertThat(deliveryRanWithin(BOUND)).isTrue();
  }

  private void announce() {
    broadcasters.getItemCountChanges().broadcast(library.getId(), library.getId());
    assertThat(deliveryRanWithin(BOUND)).isTrue();
  }

  // The delivery has a thread of its own. It gets the chance to run now, but may have to wait for
  // the registration.
  private void announceDuringTheRegistration() {
    broadcasters.getItemCountChanges().broadcast(library.getId(), library.getId());
    deliveryRanWithin(Duration.ofMillis(200));
  }

  private static boolean deliveryRanWithin(Duration bound) {
    var ran = new CountDownLatch(1);
    DELIVERY.schedule(ran::countDown);
    return Uninterruptibles.awaitUninterruptibly(ran, bound);
  }

  /** The alphabet index of each notice. It has to add up to the item count beside it. */
  private List<Map<String, Integer>> deliveredCounts() {
    return delivered.stream().map(ItemCountNoticeTest::countsIn).toList();
  }

  private static Map<String, Integer> countsIn(ExecutionResult notice) {
    var json = JsonPath.parse(notice.<Map<String, Object>>getData());
    List<Map<String, Object>> letters = json.read("$.libraryItemCountChanged.alphabetIndex");
    var counts =
        letters.stream()
            .collect(
                Collectors.toMap(
                    entry -> entry.get("letter").toString(),
                    entry -> (Integer) entry.get("count")));
    int itemCount = json.read("$.libraryItemCountChanged.itemCount");
    assertThat(counts.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(itemCount);
    return counts;
  }
}
