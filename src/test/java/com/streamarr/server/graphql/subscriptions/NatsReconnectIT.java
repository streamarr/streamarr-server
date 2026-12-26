package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.WatchStateChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.InvitationListReader;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.graphql.dto.NotificationsChange;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;

@Tag("IntegrationTest")
@DisplayName("NATS Reconnect Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ActiveStreamSubscriptionIT.RegisteringStreams.class)
// The context stays connected to this class's own NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsReconnectIT extends AbstractIntegrationTest {

  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();
  private static final Duration RECONNECT_BOUND = Duration.ofSeconds(30);
  private static final String PROFILE_EVENTS = "streamarr.profile.events";
  private static final String LIBRARY_ADDED = "libraryAdded";
  private static final String PLAYBACK_CHANGED = "playbackSessionChanged";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private NatsMessaging nats;
  @Autowired private LibraryBroadcasters libraries;
  @Autowired private LibraryContentsBroadcasters libraryContents;
  @Autowired private ActiveStreamBroadcaster activeStreams;

  @Autowired
  private KeyedSubscriptionBroadcaster<UUID, WatchStateChange> watchStateChangeBroadcaster;

  @Autowired private KeyedSubscriptionBroadcaster<UUID, NotificationsChange> notificationChanges;
  @Autowired private SubscriptionBroadcaster<ProfileShareChangedEvent> profileShareChanges;
  @Autowired private KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> managerChanges;

  @Autowired
  private KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
      invitationChanges;

  @Autowired private PlaybackSessionChanges playbackChanges;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private ApplicationEventPublisher events;

  @Autowired private FinishedSubtitleExtractions finishedSubtitleExtractions;

  private final List<RecordingSubscriber<?>> operations = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();

  @DynamicPropertySource
  static void connectThroughTheProxy(DynamicPropertyRegistry registry) {
    registry.add("nats.url", NATS::url);
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
  }

  // Another instance's change reaches this instance only once its connection to NATS is open.
  @BeforeEach
  void awaitTheConnectionToNats() throws InterruptedException {
    var profileId = UUID.randomUUID();
    var probe = operation(watchStateChangeBroadcaster.register(profileId));
    try (var otherProcess = NATS.connect()) {
      NatsTraffic.publishUntil(
          otherProcess,
          PROFILE_EVENTS,
          watchStateChangedFor(profileId).toByteArray(),
          probe::hasValues);
    }
  }

  @AfterEach
  void releaseOperations() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    operations.forEach(RecordingSubscriber::dispose);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    identities.forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should end each subscription that NATS feeds with SUBSCRIPTION_OVERFLOW when the server"
          + " instance reconnects to NATS")
  void shouldEndEachSubscriptionThatNatsFeedsWithSubscriptionOverflowWhenTheInstanceReconnects()
      throws InterruptedException {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(LIBRARY_ADDED, "subscription { libraryAdded { id } }");
    new ActiveSubscriptions(meterRegistry).awaitCount(LIBRARY_ADDED, 1);
    var natsFed =
        Map.ofEntries(
            entry("libraryStatusChanged", operation(libraries.getStatusChanges().register())),
            entry("libraryAdded", operation(libraries.getAdditions().register())),
            entry("libraryRemoved", operation(libraries.getRemovedLibraries().register())),
            entry("libraryItemAdded", operation(libraryContents.getAdditions().register(key()))),
            entry("libraryItemUpdated", operation(libraryContents.getUpdates().register(key()))),
            entry("libraryItemRemoved", operation(libraryContents.getRemovals().register(key()))),
            entry(
                "libraryItemCountChanged",
                operation(libraryContents.getItemCountChanges().register(key()))),
            entry("watchStateChanged", operation(watchStateChangeBroadcaster.register(key()))),
            entry("notificationsChanged", operation(notificationChanges.register(key()))),
            entry("profileShareChanged", operation(profileShareChanges.register())),
            entry("profileManagerChanged", operation(managerChanges.register(key()))),
            entry(
                "managerInvitationChanged",
                operation(
                    invitationChanges.register(
                        new ManagerInvitationAudience(key(), InvitationListReader.MANAGER)))),
            entry(
                "playbackSubtitleExtractionFinished",
                operation(
                    finishedSubtitleExtractions.owned(
                        key(), defaultPlaybackAuthorityBuilder().build()))),
            entry("activeStreamsChanged", operation(activeStreams.getChanges().register())),
            entry(
                "playbackSessionChanged",
                operation(
                    playbackChanges.owned(key(), defaultPlaybackAuthorityBuilder().build()))));
    var reconnected = reconnection();

    NATS.restartServer();

    awaitReconnection(reconnected);
    var ended = socket.nextMessageFor(LIBRARY_ADDED);
    assertThat(ended.path("type").asString()).isEqualTo("error");
    assertThat(ended.at("/payload/0/extensions/code").asString())
        .isEqualTo("SUBSCRIPTION_OVERFLOW");
    natsFed.forEach((field, operation) ->
        assertThat(operation.awaitError())
            .as(field)
            .isInstanceOf(SubscriptionOverflowException.class));
  }

  @Test
  @DisplayName(
      "Should deliver a change of a playback session that this server instance holds to its owner"
          + " when NATS is unavailable")
  void shouldDeliverAChangeHereToItsOwnerWhenNatsIsUnavailable() throws InterruptedException {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var start = startPlaybackBuilder().identity(auth.profileIdentityOf(viewer)).build();
    var playback = acceptedPlayback(playbackSessions.start(start));
    var playbackSessionId = playback.playbackSessionId();
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        PLAYBACK_CHANGED,
        """
        subscription { playbackSessionChanged(playbackSessionId: "%s") { id } }
        """
            .formatted(playbackSessionId));
    new ActiveSubscriptions(meterRegistry).awaitCount(PLAYBACK_CHANGED, 1);
    var reconnected = reconnection();
    NATS.cut();
    try {
      events.publishEvent(new PlaybackSessionChangedEvent(playbackSessionId));

      var delivered = socket.nextMessageFor(PLAYBACK_CHANGED);
      assertThat(delivered.at("/payload/data/playbackSessionChanged/id").asString())
          .isEqualTo(playbackSessionId.toString());
    } finally {
      NATS.restore();
      playbackSessions.close(playbackRequest(playback, start));
      awaitReconnection(reconnected);
    }
  }

  private <T> RecordingSubscriber<T> operation(Flux<T> registration) {
    var operation = new RecordingSubscriber<T>(Long.MAX_VALUE);
    operations.add(operation);
    registration.subscribe(operation);
    return operation;
  }

  // The client runs reconnect actions in registration order, so this one runs after the
  // application's own.
  private CountDownLatch reconnection() {
    var reconnected = new CountDownLatch(1);
    nats.whenReconnected(reconnected::countDown);
    return reconnected;
  }

  private static void awaitReconnection(CountDownLatch reconnected) throws InterruptedException {
    assertThat(reconnected.await(RECONNECT_BOUND.toMillis(), TimeUnit.MILLISECONDS))
        .as("a reconnection to NATS within %s", RECONNECT_BOUND)
        .isTrue();
  }

  private static UUID key() {
    return UUID.randomUUID();
  }

  private static ProfileEvent watchStateChangedFor(UUID profileId) {
    var passport =
        Passport.newBuilder()
            .setAccountId(UUID.randomUUID().toString())
            .setProfileId(profileId.toString());
    return ProfileEvent.newBuilder()
        .setServerInstanceId(UUID.randomUUID().toString())
        .setWatchStateChanged(
            WatchStateChanged.newBuilder()
                .setPassport(passport)
                .addItemIds(UUID.randomUUID().toString()))
        .build();
  }

  @Autowired private LibraryRepository libraryRepository;

  @Test
  @DisplayName("Should end the shelf with overflow when NATS reconnects")
  void shouldEndTheShelfWithOverflowWhenNatsReconnects() throws InterruptedException {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        "recently-added",
        """
        subscription { recentlyAddedMediaChanged(libraryId:"%s") { libraryId } }
        """
            .formatted(library.getId()));
    var active = new ActiveSubscriptions(meterRegistry);
    active.awaitCount("recentlyAddedMediaChanged", 1);
    var reconnected = reconnection();

    NATS.restartServer();
    awaitReconnection(reconnected);

    var ended = socket.nextMessageFor("recently-added");
    assertThat(ended.path("type").asString()).isEqualTo("error");
    assertThat(ended.at("/payload/0/extensions/code").asString())
        .isEqualTo("SUBSCRIPTION_OVERFLOW");
  }
}
