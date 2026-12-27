package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.WatchStateChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.repositories.LibraryItemScopeRepository;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.streaming.WatchHistoryRepository;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.services.library.LibraryItemChangeListener;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.watchprogress.WatchStatusService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("Profile Event Bridge Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileEventBridgeIT extends AbstractIntegrationTest {

  private static final String PROFILE_EVENTS = "streamarr.profile.events";
  private static final String WATCH_STATE = "watch-state";
  private static final String UPDATES = "updates";
  private static final Instant WATCHED_AT = Instant.parse("2001-02-03T04:05:06Z");

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private WatchHistoryRepository watchHistory;
  @Autowired private WatchStatusService watchStatus;
  @Autowired private LibraryItemScopeRepository itemScopes;
  @Autowired private KeyedSubscriptionBroadcaster<UUID, WatchStateChange> watchStateChanges;
  @Autowired private LibraryContentsBroadcasters contentsBroadcasters;
  @Autowired private SubscriptionBroadcaster<ProfileShareChangedEvent> profileShareChanges;
  @Autowired private ProfileManagersEventListener managerChanges;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private TransactionTemplate transactions;
  @Autowired private NatsMessaging nats;
  @Autowired private ServerInstance serverInstance;
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<Disposable> recordings = new ArrayList<>();
  private final List<Movie> createdMovies = new ArrayList<>();
  private AuthTestSupport.TestIdentity identity;
  private Library library;
  private KeyedSubscriptionBroadcaster<UUID, WatchStateChange> otherWatchStateChanges;
  private NatsMessaging otherNats;
  private ProfileEventBridge otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    identity = auth.createIdentity();
    var natsServer = NatsServerContainer.shared();
    otherWatchStateChanges =
        KeyedSubscriptionBroadcaster.<UUID, WatchStateChange>builder()
            .field("watchStateChanged")
            .meterRegistry(new SimpleMeterRegistry())
            .deliveryScheduler(Schedulers.immediate())
            .operationBuffer(64)
            .build();
    otherNats = new NatsMessaging(new NatsProperties(natsServer.url()));
    otherInstance =
        ProfileEventBridge.builder()
            .nats(otherNats)
            .serverInstance(new ServerInstance())
            .watchStates(new WatchStateEventListener(otherWatchStateChanges))
            .libraryItemChanges(new LibraryItemChangeListener(itemScopes, _ -> {}))
            .shareChanges(new ProfileShareEventListener(profileShareChanges))
            .managerChanges(managerChanges)
            .build();
    otherNats.start();
    otherProcess = natsServer.connect();
    awaitReceiving(watchStateChanges);
    awaitReceiving(otherWatchStateChanges);
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    recordings.forEach(Disposable::dispose);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    otherNats.stop();
    otherProcess.close();
    auth.deleteIdentity(identity);
    movies.deleteAll(createdMovies);
    if (library != null) {
      libraries.delete(library);
    }
  }

  @Test
  @DisplayName(
      "Should deliver the stored watch state only to the changed Profile when another server"
          + " instance changes it")
  void shouldDeliverTheStoredWatchStateOnlyToTheChangedProfileWhenAnotherInstanceChangesIt() {
    var member = auth.createHouseholdMemberIdentity(identity);
    var first = createMovie();
    var second = createMovie();
    var marker = createMovie();
    watchHistory.saveAll(List.of(watched(first), watched(second)));
    var watcher = subscribedAs(identity);
    var otherProfile = subscribedAs(member);

    otherInstance.onWatchStateChanged(changeFor(identity, first, second));
    otherInstance.onWatchStateChanged(changeFor(member, marker));

    assertThat(lastWatchedByItem(next(watcher, WATCH_STATE)))
        .isEqualTo(Map.of(first.getId(), WATCHED_AT, second.getId(), WATCHED_AT));
    assertThat(Set.of(updatedItem(watcher), updatedItem(watcher)))
        .containsExactlyInAnyOrder(first.getId(), second.getId());
    assertThat(next(otherProfile, WATCH_STATE).path("items").valueStream())
        .extracting(item -> item.path("id").asString())
        .containsExactly(marker.getId().toString());
    assertThat(updatedItem(otherProfile)).isEqualTo(marker.getId());
  }

  @Test
  @DisplayName(
      "Should deliver a change on this instance to local subscribers once when NATS delivers the"
          + " change back")
  void shouldDeliverAChangeOnThisInstanceToLocalSubscribersOnceWhenNatsDeliversTheChangeBack() {
    var movie = createMovie();
    var profileId = identity.profile().getId();
    var local = recording(watchStateChanges.register(profileId));
    var other = recording(otherWatchStateChanges.register(profileId));
    watchStatus.markWatched(auth.profileIdentityOf(identity), movie.getId());
    // NATS sends this instance its own change before the other instance's later one.
    assertThat(other.take()).isEqualTo(new WatchStateChange(Set.of(movie.getId())));
    var laterItemId = UUID.randomUUID();

    otherInstance.onWatchStateChanged(
        WatchStateChangedEvent.builder()
            .accountId(identity.account().getId())
            .profileId(profileId)
            .itemIds(Set.of(laterItemId))
            .build());

    assertThat(local.take()).isEqualTo(new WatchStateChange(Set.of(movie.getId())));
    assertThat(local.take()).isEqualTo(new WatchStateChange(Set.of(laterItemId)));
  }

  @Test
  @DisplayName(
      "Should publish only the committed change, after commit, when a change before it rolls back")
  void shouldPublishOnlyTheCommittedChangeAfterCommitWhenAChangeBeforeItRollsBack()
      throws InterruptedException {
    var rolledBack = createMovie();
    var committed = createMovie();
    var published = NatsTraffic.listen(otherProcess, PROFILE_EVENTS, ProfileEvent.parser());
    var beforeCompletion = profileEvent(UUID.randomUUID(), watchStateChanged(identity));
    var viewer = auth.profileIdentityOf(identity);

    transactions.executeWithoutResult(transaction -> {
      watchStatus.markWatched(viewer, rolledBack.getId());
      transaction.setRollbackOnly();
    });
    transactions.executeWithoutResult(_ -> {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void beforeCompletion() {
              nats.publish(NatsSubject.PROFILE_EVENTS, beforeCompletion);
            }
          });
      watchStatus.markWatched(viewer, committed.getId());
    });

    assertThat(
            published.through(
                profileEvent(serverInstance.id(), watchStateChanged(identity, committed))))
        .contains(beforeCompletion)
        .noneMatch(receipt -> receipt.toString().contains(rolledBack.getId().toString()));
  }

  @Test
  @DisplayName(
      "Should deliver only the next change when another instance publishes a kind of event this"
          + " instance does not know before it")
  void shouldDeliverOnlyTheNextChangeWhenAnUnknownKindOfEventComesBeforeIt() {
    var unknownKindTarget = createMovie();
    var known = createMovie();
    var changes = recording(watchStateChanges.register(identity.profile().getId()));
    var updates = recording(contentsBroadcasters.getUpdates().register(library.getId()));
    var otherInstanceId = UUID.randomUUID().toString();

    otherProcess.publish(
        PROFILE_EVENTS,
        ProfileEvent.newBuilder()
            .setServerInstanceId(otherInstanceId)
            .setUnknownFields(
                NatsTraffic.newerKindCarrying(
                    watchStateChanged(identity, unknownKindTarget).build()))
            .build()
            .toByteArray());
    otherProcess.publish(
        PROFILE_EVENTS,
        ProfileEvent.newBuilder()
            .setServerInstanceId(otherInstanceId)
            .setWatchStateChanged(watchStateChanged(identity, known))
            .build()
            .toByteArray());

    assertThat(changes.take()).isEqualTo(new WatchStateChange(Set.of(known.getId())));
    assertThat(updates.take().itemId()).isEqualTo(known.getId());
  }

  private void awaitReceiving(KeyedSubscriptionBroadcaster<UUID, WatchStateChange> receiving) {
    var probedProfileId = UUID.randomUUID();
    var probed = recording(receiving.register(probedProfileId));
    var probe =
        ProfileEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setWatchStateChanged(
                WatchStateChanged.newBuilder()
                    .setPassport(
                        Passport.newBuilder()
                            .setAccountId(UUID.randomUUID().toString())
                            .setProfileId(probedProfileId.toString())))
            .build()
            .toByteArray();
    NatsTraffic.publishUntil(otherProcess, PROFILE_EVENTS, probe, probed::hasValues);
  }

  private GraphQlTransportWsTestClient subscribedAs(AuthTestSupport.TestIdentity viewer) {
    var activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    var watchStates = activeSubscriptions.count("watchStateChanged");
    var updates = activeSubscriptions.count("libraryItemUpdated");
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        WATCH_STATE,
        """
        subscription { watchStateChanged { items {
          ... on Movie { id selectedProfileState { watchState { lastWatchedAt } } }
        } } }
        """);
    socket.subscribe(
        UPDATES,
        "subscription { libraryItemUpdated(libraryId: \"%s\") { itemId } }"
            .formatted(library.getId()));
    activeSubscriptions.awaitCount("watchStateChanged", (int) watchStates + 1);
    activeSubscriptions.awaitCount("libraryItemUpdated", (int) updates + 1);
    return socket;
  }

  private static JsonNode next(GraphQlTransportWsTestClient socket, String operation) {
    var message = socket.nextMessageFor(operation);
    assertThat(message.path("type").asString()).isEqualTo("next");
    assertThat(message.path("payload").has("errors")).as("errors in %s", message).isFalse();
    return message.path("payload").path("data").valueStream().findFirst().orElseThrow();
  }

  private static UUID updatedItem(GraphQlTransportWsTestClient socket) {
    return UUID.fromString(next(socket, UPDATES).path("itemId").asString());
  }

  private static Map<UUID, Instant> lastWatchedByItem(JsonNode change) {
    return change
        .path("items")
        .valueStream()
        .collect(
            Collectors.toMap(
                item -> UUID.fromString(item.path("id").asString()),
                item ->
                    OffsetDateTime.parse(
                            item.at("/selectedProfileState/watchState/lastWatchedAt").asString())
                        .toInstant()));
  }

  private WatchHistory watched(Movie movie) {
    return WatchHistory.builder()
        .profileId(identity.profile().getId())
        .collectableId(movie.getId())
        .watchedAt(WATCHED_AT)
        .durationSeconds(3600)
        .build();
  }

  private static WatchStateChangedEvent changeFor(
      AuthTestSupport.TestIdentity viewer, Movie... changed) {
    return WatchStateChangedEvent.builder()
        .accountId(viewer.account().getId())
        .profileId(viewer.profile().getId())
        .itemIds(idsOf(changed))
        .build();
  }

  private static WatchStateChanged.Builder watchStateChanged(
      AuthTestSupport.TestIdentity viewer, Movie... changed) {
    return WatchStateChanged.newBuilder()
        .setPassport(
            Passport.newBuilder()
                .setAccountId(viewer.account().getId().toString())
                .setProfileId(viewer.profile().getId().toString()))
        .addAllItemIds(idsOf(changed).stream().map(UUID::toString).toList());
  }

  private static ProfileEvent profileEvent(
      UUID serverInstanceId, WatchStateChanged.Builder change) {
    return ProfileEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setWatchStateChanged(change)
        .build();
  }

  private static Set<UUID> idsOf(Movie... changed) {
    return Arrays.stream(changed).map(Movie::getId).collect(Collectors.toSet());
  }

  private Movie createMovie() {
    if (library == null) {
      library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    }

    var movie =
        movies.saveAndFlush(
            Movie.builder()
                .title("Movie " + UUID.randomUUID())
                .titleSort("Movie")
                .library(library)
                .build());
    createdMovies.add(movie);
    return movie;
  }

  private <T> RecordingSubscriber<T> recording(Flux<T> registration) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    registration.subscribe(subscriber);
    recordings.add(subscriber);
    return subscriber;
  }
}
