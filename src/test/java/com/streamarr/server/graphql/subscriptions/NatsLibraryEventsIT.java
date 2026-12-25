package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_MOVIE;
import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_OTHER;
import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_SERIES;
import static com.streamarr.server.graphql.subscriptions.LibrarySubscriptionsInstance.awaitReceivingFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.library.v1.Certification;
import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryItemAdded;
import com.streamarr.library.v1.LibraryItemCountChanged;
import com.streamarr.library.v1.LibraryItemRemoved;
import com.streamarr.library.v1.LibraryItemUpdated;
import com.streamarr.library.v1.LibraryRemoved;
import com.streamarr.library.v1.LibraryStatusChanged;
import com.streamarr.library.v1.RecentlyAddedMediaChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.graphql.dto.RemovedLibrary;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.events.library.LibraryAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemCountChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.library.LibraryAdministrationService;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionActivity;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

@Tag("IntegrationTest")
@DisplayName("NATS Library Events Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PlaybackSubscriptionIT.StreamsWithoutAWorker.class)
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsLibraryEventsIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final ContentRating FORMER_CERTIFICATION = new ContentRating("MPAA", "PG", "US");

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private LibraryAdministrationService administration;
  @Autowired private LibraryQueryService libraryQueries;
  @Autowired private LibraryBroadcasters broadcasters;
  @Autowired private LibraryContentsBroadcasters contentsBroadcasters;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactions;
  @Autowired private NatsMessaging nats;
  @Autowired private ServerInstance serverInstance;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private FakeCreatingStreamingService streams;
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private final List<UUID> libraryIds = new ArrayList<>();
  private final List<RecordingSubscriber<?>> subscribers = new ArrayList<>();
  private LibrarySubscriptionsInstance otherInstance;
  private Connection otherProcess;
  private StoredMediaPlayback playback;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    playback =
        StoredMediaPlayback.builder()
            .libraries(libraries)
            .mediaFiles(mediaFiles)
            .playbackSessions(playbackSessions)
            .auth(auth)
            .build();
    var natsServer = NatsServerContainer.shared();
    otherInstance = new LibrarySubscriptionsInstance(natsServer.url(), libraryQueries);
    otherProcess = natsServer.connect();
    awaitReceivingFrom(otherProcess, contentsBroadcasters);
    awaitReceivingFrom(otherProcess, otherInstance.getContentsBroadcasters());
  }

  @AfterEach
  void releaseResources() {
    assertAll(
        "releasing what the test created",
        () -> subscribers.forEach(RecordingSubscriber::dispose),
        () -> Optional.ofNullable(otherInstance).ifPresent(LibrarySubscriptionsInstance::close),
        this::disconnectOtherProcess,
        playback::close,
        () -> libraryIds.forEach(libraries::deleteById),
        () -> identities.forEach(auth::deleteIdentity));
  }

  private void disconnectOtherProcess() throws InterruptedException {
    if (otherProcess == null) {
      return;
    }

    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should deliver the removal to another server instance when a ServerAdmin removes a library")
  void shouldDeliverTheRemovalToAnotherServerInstanceWhenAServerAdminRemovesALibrary() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var otherRemovals = recording(otherInstance.getBroadcasters().getRemovedLibraries());

    removeLibrary(library.getId());

    assertThat(otherRemovals.take()).isEqualTo(new RemovedLibrary(library.getId()));
  }

  @Test
  @DisplayName(
      "Should deliver its own removal to local subscribers once when NATS delivers the removal"
          + " back")
  void shouldDeliverItsOwnRemovalToLocalSubscribersOnceWhenNatsDeliversTheRemovalBack() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var localRemovals = recording(broadcasters.getRemovedLibraries());
    var otherRemovals = recording(otherInstance.getBroadcasters().getRemovedLibraries());
    removeLibrary(library.getId());
    // NATS sends this instance its own removal before the other instance's later one.
    assertThat(otherRemovals.take()).isEqualTo(new RemovedLibrary(library.getId()));
    var laterLibraryId = UUID.randomUUID();

    otherInstance.getBridge().onLibraryRemoved(new LibraryRemovedEvent(laterLibraryId, Set.of()));

    assertThat(localRemovals.take()).isEqualTo(new RemovedLibrary(library.getId()));
    assertThat(localRemovals.take()).isEqualTo(new RemovedLibrary(laterLibraryId));
  }

  @Test
  @DisplayName(
      "Should end only the removed library's playback on this server instance when another server"
          + " instance removes a library")
  void shouldEndOnlyTheRemovedLibrarysPlaybackHereWhenAnotherServerInstanceRemovesALibrary() {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var removedLibrary = playback.library();
    var removed = playback.startedPlayback(viewer, removedLibrary);
    var kept = playback.startedPlayback(viewer, playback.library());
    var marker = UUID.randomUUID();
    var markers = recording(contentsBroadcasters.getItemCountChanges().register(marker));
    playback.deleteRows(removedLibrary);

    otherInstance
        .getBridge()
        .onLibraryRemoved(
            new LibraryRemovedEvent(removedLibrary.getId(), Set.of(removed.mediaFileId())));
    // NATS delivers the other instance's messages in order, so the removal is handled first.
    otherInstance.getBridge().onLibraryItemCountChanged(new LibraryItemCountChangedEvent(marker));

    assertThat(markers.take()).isEqualTo(marker);
    assertThat(playbackSessions.activity())
        .extracting(PlaybackSessionActivity::playbackSessionId)
        .as("this server instance's open playback sessions after the removal")
        .contains(kept.playbackSessionId())
        .doesNotContain(removed.playbackSessionId());
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .as("this server instance's stream sessions after the removal")
        .contains(kept.streamSessionId())
        .doesNotContain(removed.streamSessionId());
  }

  @Test
  @DisplayName(
      "Should push the committed library to a GraphQL subscriber when another server instance adds"
          + " a library")
  void shouldPushTheCommittedLibraryToAGraphQlSubscriberWhenAnotherServerInstanceAddsALibrary() {
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);
    var activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    try (var socket =
        GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(administrator))) {
      socket.subscribe("added", "subscription { libraryAdded { id name } }");
      activeSubscriptions.awaitCount("libraryAdded", 1);
      var library =
          libraries.saveAndFlush(
              LibraryFixtureCreator.buildFakeLibrary().toBuilder().name("Shared Library").build());
      libraryIds.add(library.getId());

      otherInstance.getBridge().onLibraryAdded(new LibraryAddedEvent(library.getId()));

      var payload = socket.nextMessageFor("added").path("payload");
      assertThat(payload.path("errors").isMissingNode()).isTrue();
      var added = payload.path("data").path("libraryAdded");
      assertThat(added.path("id").asString()).isEqualTo(library.getId().toString());
      assertThat(added.path("name").asString()).isEqualTo("Shared Library");
    }

    activeSubscriptions.awaitNoneActive();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("bridgedEvents")
  @DisplayName(
      "Should publish only the committed change, as its bare message, when a change before it"
          + " rolls back")
  void shouldPublishOnlyTheCommittedChangeWhenAChangeBeforeItRollsBack(BridgedEvent bridged)
      throws InterruptedException {
    var published = publishedLibraryEvents();
    var rolledBack = BridgedIds.random();
    var committed = BridgedIds.random();

    transactions.executeWithoutResult(transaction -> {
      events.publishEvent(bridged.event().apply(rolledBack));
      transaction.setRollbackOnly();
    });
    transactions.executeWithoutResult(_ -> events.publishEvent(bridged.event().apply(committed)));

    assertThat(receiptsThrough(published, bridged.message().apply(committed)))
        .noneMatch(rolledBack::namedIn);
  }

  @Test
  @DisplayName("Should publish only after commit when a library is removed")
  void shouldPublishOnlyAfterCommitWhenALibraryIsRemoved() throws InterruptedException {
    var published = publishedLibraryEvents();
    var libraryId = UUID.randomUUID();
    var beforeCompletion =
        LibraryEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setLibraryItemCountChanged(
                LibraryItemCountChanged.newBuilder().setLibraryId(UUID.randomUUID().toString()))
            .build();

    transactions.executeWithoutResult(_ -> {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void beforeCompletion() {
              nats.publish(NatsSubject.LIBRARY_EVENTS, beforeCompletion);
            }
          });
      events.publishEvent(new LibraryRemovedEvent(libraryId, Set.of()));
    });

    assertThat(receiptsThrough(published, libraryRemoved(libraryId))).contains(beforeCompletion);
  }

  @Test
  @DisplayName(
      "Should publish an item count notice when the notice is pushed outside a transaction")
  void shouldPublishAnItemCountNoticeWhenTheNoticeIsPushedOutsideATransaction()
      throws InterruptedException {
    var published = publishedLibraryEvents();
    var libraryId = UUID.randomUUID();

    events.publishEvent(new LibraryItemCountChangedEvent(libraryId));

    assertThat(receiptsThrough(published, itemCountChanged(libraryId))).isNotEmpty();
  }

  static Stream<BridgedEvent> bridgedEvents() {
    return Stream.of(
        new BridgedEvent(
            "library added",
            ids -> new LibraryAddedEvent(ids.library()),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryAdded(
                        LibraryAdded.newBuilder().setLibraryId(ids.library().toString()))),
        new BridgedEvent(
            "library removed",
            ids -> new LibraryRemovedEvent(ids.library(), Set.of()),
            ids -> libraryRemoved(ids.library())),
        new BridgedEvent(
            "library status changed",
            ids -> new LibraryStatusChangedEvent(ids.library()),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryStatusChanged(
                        LibraryStatusChanged.newBuilder().setLibraryId(ids.library().toString()))),
        new BridgedEvent(
            "library item added",
            ids ->
                LibraryItemAddedEvent.builder()
                    .libraryId(ids.library())
                    .itemId(ids.item())
                    .kind(MediaType.OTHER)
                    .build(),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryItemAdded(
                        LibraryItemAdded.newBuilder()
                            .setLibraryId(ids.library().toString())
                            .setItemId(ids.item().toString())
                            .setKind(MEDIA_TYPE_OTHER))),
        new BridgedEvent(
            "library item updated for every Profile",
            ids ->
                LibraryItemUpdatedEvent.builder()
                    .libraryId(ids.library())
                    .itemId(ids.item())
                    .kind(MediaType.SERIES)
                    .audience(LibraryItemAudience.everyProfile())
                    .formerCertification(FORMER_CERTIFICATION)
                    .build(),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryItemUpdated(
                        LibraryItemUpdated.newBuilder()
                            .setLibraryId(ids.library().toString())
                            .setItemId(ids.item().toString())
                            .setKind(MEDIA_TYPE_SERIES)
                            .addFormerCertifications(certificationMessage()))),
        new BridgedEvent(
            "library item removed",
            ids ->
                LibraryItemRemovedEvent.builder()
                    .libraryId(ids.library())
                    .itemId(ids.item())
                    .kind(MediaType.MOVIE)
                    .formerCertification(FORMER_CERTIFICATION)
                    .build(),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryItemRemoved(
                        LibraryItemRemoved.newBuilder()
                            .setLibraryId(ids.library().toString())
                            .setItemId(ids.item().toString())
                            .setKind(MEDIA_TYPE_MOVIE)
                            .addFormerCertifications(certificationMessage()))),
        new BridgedEvent(
            "recently added media changed",
            ids ->
                new RecentlyAddedMediaChangedEvent(
                    ids.library(), ids.item(), List.of(FORMER_CERTIFICATION)),
            ids ->
                LibraryEvent.newBuilder()
                    .setRecentlyAddedMediaChanged(
                        RecentlyAddedMediaChanged.newBuilder()
                            .setLibraryId(ids.library().toString())
                            .setItemId(ids.item().toString())
                            .addFormerCertifications(certificationMessage()))),
        new BridgedEvent(
            "library item count changed",
            ids -> new LibraryItemCountChangedEvent(ids.library()),
            ids -> itemCountChanged(ids.library())));
  }

  private Subscription publishedLibraryEvents() throws InterruptedException {
    var published = otherProcess.subscribe("streamarr.library.events");
    try {
      otherProcess.flush(BOUND);
    } catch (TimeoutException e) {
      throw new AssertionError("NATS did not confirm the subscription within " + BOUND, e);
    }

    return published;
  }

  // Reads the subject's messages up to the expected one, which carries no headers.
  private List<LibraryEvent> receiptsThrough(Subscription published, LibraryEvent.Builder expected)
      throws InterruptedException {
    var through = expected.setServerInstanceId(serverInstance.id().toString()).build();
    var receipts = new ArrayList<LibraryEvent>();
    var deadline = System.nanoTime() + BOUND.toNanos();
    for (var receipt = LibraryEvent.getDefaultInstance(); !receipt.equals(through); ) {
      var remaining = Duration.ofNanos(deadline - System.nanoTime());
      var message = remaining.isPositive() ? published.nextMessage(remaining) : null;
      assertThat(message).as("%s within %s", through, BOUND).isNotNull();
      receipt = parse(message.getData());
      receipts.add(receipt);
      assertThat(message.hasHeaders()).isFalse();
    }

    return receipts;
  }

  private static LibraryEvent parse(byte[] data) {
    try {
      return LibraryEvent.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A message on the subject is not a library event", e);
    }
  }

  private static LibraryEvent.Builder libraryRemoved(UUID libraryId) {
    return LibraryEvent.newBuilder()
        .setLibraryRemoved(LibraryRemoved.newBuilder().setLibraryId(libraryId.toString()));
  }

  private static Certification certificationMessage() {
    return Certification.newBuilder().setSystem("MPAA").setValue("PG").setCountry("US").build();
  }

  private static LibraryEvent.Builder itemCountChanged(UUID libraryId) {
    return LibraryEvent.newBuilder()
        .setLibraryItemCountChanged(
            LibraryItemCountChanged.newBuilder().setLibraryId(libraryId.toString()));
  }

  record BridgedEvent(
      String name,
      Function<BridgedIds, Object> event,
      Function<BridgedIds, LibraryEvent.Builder> message) {

    @Override
    public String toString() {
      return name;
    }
  }

  record BridgedIds(UUID library, UUID item) {

    static BridgedIds random() {
      return new BridgedIds(UUID.randomUUID(), UUID.randomUUID());
    }

    boolean namedIn(LibraryEvent receipt) {
      var text = receipt.toString();
      return text.contains(library.toString()) || text.contains(item.toString());
    }
  }

  private void removeLibrary(UUID libraryId) {
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);
    assertThat(administration.removeLibrary(auth.identityOf(administrator), libraryId))
        .isInstanceOf(Outcome.Accepted.class);
  }

  private <T> RecordingSubscriber<T> recording(SubscriptionBroadcaster<T> broadcaster) {
    return recording(broadcaster.register());
  }

  private <T> RecordingSubscriber<T> recording(Flux<T> registration) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    subscribers.add(subscriber);
    registration.subscribe(subscriber);
    return subscriber;
  }

  @Autowired private MovieRepository movies;

  @Test
  @DisplayName("Should send Recently added media when another instance publishes an arrival")
  void shouldSendRecentlyAddedMediaWhenAnotherInstancePublishesAnArrival() {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    libraryIds.add(library.getId());
    var movie =
        movies.saveAndFlush(
            Movie.builder()
                .library(library)
                .title("Sunrise")
                .addedAt(Instant.parse("2018-01-01T00:00:00Z"))
                .build());
    mediaFiles.saveAndFlush(
        MediaFile.builder()
            .mediaId(movie.getId())
            .libraryId(library.getId())
            .filepathUri("file:///" + UUID.randomUUID() + "/Sunrise.mkv")
            .filename("Sunrise.mkv")
            .status(MediaFileStatus.MATCHED)
            .build());
    var active = new ActiveSubscriptions(meterRegistry);
    try (var socket =
        GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer))) {
      socket.subscribe(
          "arrival",
          """
          subscription { recentlyAddedMediaChanged(libraryId:"%s"){placement {... on RecentlyAddedEdge {node {id item {... on Movie {title}}}}}} }
          """
              .formatted(library.getId()));
      active.awaitCount("recentlyAddedMediaChanged", 1);
      otherInstance
          .getBridge()
          .onRecentlyAddedMediaChanged(
              new RecentlyAddedMediaChangedEvent(library.getId(), movie.getId()));
      var message = socket.nextMessageFor("arrival").path("payload");
      assertThat(message.has("errors")).as(message.toPrettyString()).isFalse();
      var change = message.at("/data/recentlyAddedMediaChanged");
      assertThat(change.at("/placement/node/item/title").asString()).isEqualTo("Sunrise");
      assertThat(change.at("/placement/node/id").asString()).isEqualTo(movie.getId().toString());
    } finally {
      movies.deleteById(movie.getId());
    }

    active.awaitNoneActive();
  }
}
