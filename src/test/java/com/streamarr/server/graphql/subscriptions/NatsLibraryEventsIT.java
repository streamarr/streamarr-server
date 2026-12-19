package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_MOVIE;
import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_OTHER;
import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_SERIES;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.graphql.subscriptions.LibrarySubscriptionsInstance.awaitReceivingFrom;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryItemAdded;
import com.streamarr.library.v1.LibraryItemCountChanged;
import com.streamarr.library.v1.LibraryItemRemoved;
import com.streamarr.library.v1.LibraryItemUpdated;
import com.streamarr.library.v1.LibraryRemoved;
import com.streamarr.library.v1.LibraryStatusChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.graphql.dto.RemovedLibrary;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.events.library.LibraryAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemCountChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.library.LibraryAdministrationService;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.PlaybackSessionActivity;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
  private final List<UUID> mediaFileIds = new ArrayList<>();
  private final List<UUID> libraryIds = new ArrayList<>();
  private LibrarySubscriptionsInstance otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    var natsServer = NatsServerContainer.shared();
    otherInstance = new LibrarySubscriptionsInstance(natsServer.url(), libraryQueries);
    otherProcess = natsServer.connect();
    awaitReceivingFrom(otherProcess, contentsBroadcasters);
    awaitReceivingFrom(otherProcess, otherInstance.getContentsBroadcasters());
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    otherInstance.close();
    otherProcess.close();
    playbackSessions.closeMediaFiles(Set.copyOf(mediaFileIds));
    mediaFileIds.forEach(mediaFiles::deleteById);
    libraryIds.forEach(libraries::deleteById);
    identities.forEach(auth::deleteIdentity);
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
    var removedLibrary = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var keptLibrary = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    libraryIds.add(keptLibrary.getId());
    var removed = startedPlayback(viewer, storedMediaFile(removedLibrary));
    var kept = startedPlayback(viewer, storedMediaFile(keptLibrary));
    mediaFileIds.add(kept.mediaFileId());
    var marker = UUID.randomUUID();
    var markers = recording(contentsBroadcasters.getItemCountChanges().register(marker));

    removeOnAnotherServerInstance(removedLibrary, removed.mediaFileId());
    // NATS delivers the other instance's messages in order, so the removal is handled first.
    otherInstance.getBridge().onLibraryItemCountChanged(new LibraryItemCountChangedEvent(marker));

    assertThat(markers.take()).isEqualTo(marker);
    markers.dispose();
    assertThat(playbackSessions.activity())
        .extracting(PlaybackSessionActivity::playbackSessionId)
        .as("this server instance's open playback sessions after the removal")
        .contains(kept.playbackSessionId())
        .doesNotContain(removed.playbackSessionId());
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getSessionId)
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
                    .build(),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryItemUpdated(
                        LibraryItemUpdated.newBuilder()
                            .setLibraryId(ids.library().toString())
                            .setItemId(ids.item().toString())
                            .setKind(MEDIA_TYPE_SERIES))),
        new BridgedEvent(
            "library item removed",
            ids ->
                LibraryItemRemovedEvent.builder()
                    .libraryId(ids.library())
                    .itemId(ids.item())
                    .kind(MediaType.MOVIE)
                    .build(),
            ids ->
                LibraryEvent.newBuilder()
                    .setLibraryItemRemoved(
                        LibraryItemRemoved.newBuilder()
                            .setLibraryId(ids.library().toString())
                            .setItemId(ids.item().toString())
                            .setKind(MEDIA_TYPE_MOVIE))),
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

  private MediaFile storedMediaFile(Library library) {
    return mediaFiles.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename(UUID.randomUUID() + ".mkv")
            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
            .build());
  }

  private StartedPlayback startedPlayback(AuthTestSupport.TestIdentity viewer, MediaFile file) {
    var started =
        acceptedPlayback(
            playbackSessions.start(
                startPlaybackBuilder()
                    .identity(auth.profileIdentityOf(viewer))
                    .mediaFileId(file.getId())
                    .build()));
    return new StartedPlayback(
        started.playbackSessionId(),
        started.currentFormatAttempt().streamSessionId(),
        file.getId());
  }

  // Another server instance's removal deletes the rows, then its bridge publishes after the commit.
  private void removeOnAnotherServerInstance(Library library, UUID mediaFileId) {
    mediaFiles.deleteById(mediaFileId);
    libraries.deleteById(library.getId());
    otherInstance
        .getBridge()
        .onLibraryRemoved(new LibraryRemovedEvent(library.getId(), Set.of(mediaFileId)));
  }

  private record StartedPlayback(UUID playbackSessionId, UUID streamSessionId, UUID mediaFileId) {}

  private static <T> RecordingSubscriber<T> recording(SubscriptionBroadcaster<T> broadcaster) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    broadcaster.register().subscribe(subscriber);
    return subscriber;
  }

  private static <T> RecordingSubscriber<T> recording(Flux<T> registration) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    registration.subscribe(subscriber);
    return subscriber;
  }
}
