package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.ProfileShareChanged;
import com.streamarr.profile.v1.ShareChangeKind;
import com.streamarr.profile.v1.ShareLiveness;
import com.streamarr.profile.v1.ShareStatus;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.repositories.LibraryItemScopeRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.library.LibraryItemChangeListener;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("Profile Share Event Bridge Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileShareEventBridgeIT extends AbstractIntegrationTest {

  private static final String PROFILE_EVENTS = "streamarr.profile.events";
  private static final String FIELD = "profileShareChanged";
  private static final String SHARES = "shares";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private ProfileRepository profiles;
  @Autowired private ProfileManagerRepository managers;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private LibraryItemScopeRepository itemScopes;
  @Autowired private SubscriptionBroadcaster<ProfileShareChangedEvent> shareChanges;
  @Autowired private ProfileManagersEventListener managerChanges;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ServerInstance serverInstance;
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<Disposable> recordings = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private AuthTestSupport.TestIdentity manager;
  private AuthTestSupport.TestIdentity host;
  private Profile profile;
  private SubscriptionBroadcaster<ProfileShareChangedEvent> otherShareChanges;
  private NatsMessaging otherNats;
  private ProfileEventBridge otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    manager = identity();
    host = identity();
    profile = managedProfile();
    var natsServer = NatsServerContainer.shared();
    otherShareChanges =
        SubscriptionBroadcaster.<ProfileShareChangedEvent>builder()
            .field(FIELD)
            .meterRegistry(new SimpleMeterRegistry())
            .deliveryScheduler(Schedulers.immediate())
            .operationBuffer(64)
            .build();
    otherNats = new NatsMessaging(new NatsProperties(natsServer.url()));
    otherInstance =
        ProfileEventBridge.builder()
            .nats(otherNats)
            .serverInstance(new ServerInstance())
            .watchStates(new WatchStateEventListener(unusedWatchStateChanges()))
            .libraryItemChanges(new LibraryItemChangeListener(itemScopes, _ -> {}))
            .shareChanges(new ProfileShareEventListener(otherShareChanges))
            .managerChanges(managerChanges)
            .build();
    otherNats.start();
    otherProcess = natsServer.connect();
    awaitReceiving(shareChanges);
    awaitReceiving(otherShareChanges);
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    recordings.forEach(Disposable::dispose);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    otherNats.stop();
    otherProcess.close();
    identities.reversed().forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver the stored share only to its two sides when another server instance changes"
          + " it")
  void shouldDeliverTheStoredShareOnlyToItsTwoSidesWhenAnotherServerInstanceChangesIt() {
    var stranger = identity();
    var hostSocket = subscribedAs(host);
    var managerSocket = subscribedAs(manager);
    var strangerSocket = subscribedAs(stranger);
    var share = activeShare(host);
    var strangersShare = activeShare(stranger);

    otherInstance.onProfileShareChanged(liveChange(share));
    otherInstance.onProfileShareChanged(liveChange(strangersShare));

    assertThat(List.of(next(hostSocket), next(managerSocket)))
        .hasSize(2)
        .allSatisfy(change -> {
          assertThat(change.at("/share/id").asString()).isEqualTo(share.getId().toString());
          assertThat(change.at("/share/status").asString()).isEqualTo("ACTIVE");
          assertThat(change.at("/share/profile/name").asString()).isEqualTo(profile.getName());
        });
    assertThat(next(strangerSocket).path("shareId").asString())
        .isEqualTo(strangersShare.getId().toString());
  }

  @Test
  @DisplayName(
      "Should tell the Household only that its share ended when another server instance ends it")
  void shouldTellTheHouseholdOnlyThatItsShareEndedWhenAnotherServerInstanceEndsIt() {
    var hostSocket = subscribedAs(host);
    var managerSocket = subscribedAs(manager);
    var share = endedShare(host);

    otherInstance.onProfileShareChanged(liveChange(share));

    var endedForHost = next(hostSocket).path("share");
    assertThat(endedForHost.path("status").asString()).isEqualTo("ENDED");
    assertThat(endedForHost.path("profile").isNull()).isTrue();
    assertThat(next(managerSocket).at("/share/profile/name").asString())
        .isEqualTo(profile.getName());
  }

  @Test
  @DisplayName(
      "Should tell the Household nothing of a share that was already over when another server"
          + " instance changes it")
  void shouldTellTheHouseholdNothingOfAShareThatWasAlreadyOverWhenAnotherInstanceChangesIt() {
    var hostSocket = subscribedAs(host);
    var over = endedShare(host);
    var live = activeShare(host);

    otherInstance.onProfileShareChanged(new ProfileShareChangedEvent(ChangedShare.of(over), false));
    otherInstance.onProfileShareChanged(liveChange(live));

    assertThat(next(hostSocket).path("shareId").asString()).isEqualTo(live.getId().toString());
  }

  @Test
  @DisplayName("Should remove the share for its Household when another server instance deletes it")
  void shouldRemoveTheShareForItsHouseholdWhenAnotherServerInstanceDeletesIt() {
    var hostSocket = subscribedAs(host);
    var share = activeShare(host);
    var changed = ChangedShare.of(share);
    transactions.executeWithoutResult(_ -> shares.deleteById(share.getId()));

    otherInstance.onProfileShareChanged(new ProfileShareChangedEvent(changed, true, true));

    var removal = next(hostSocket);
    assertThat(removal.path("shareId").asString()).isEqualTo(share.getId().toString());
    assertThat(removal.at("/share/__typename").asString()).isEqualTo("RemovedProfileShare");
    assertThat(removal.at("/share/shareId").asString()).isEqualTo(share.getId().toString());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ProfileShareStatus.class)
  @DisplayName("Should give another server instance the change as made when a share changes here")
  void shouldGiveAnotherServerInstanceTheChangeAsMadeWhenAShareChangesHere(
      ProfileShareStatus status) {
    var stored = change(status, false);
    var removed = change(status, true);
    var received = recording(otherShareChanges, stored, removed);

    commit(stored);
    commit(removed);

    assertThat(received.take()).isEqualTo(stored);
    assertThat(received.take()).isEqualTo(removed);
  }

  @Test
  @DisplayName(
      "Should deliver a change on this instance to local subscribers once when NATS delivers the"
          + " change back")
  void shouldDeliverAChangeOnThisInstanceToLocalSubscribersOnceWhenNatsDeliversTheChangeBack() {
    var here = change(ProfileShareStatus.ACTIVE, false);
    var there = change(ProfileShareStatus.ACTIVE, false);
    var local = recording(shareChanges, here, there);
    var other = recording(otherShareChanges, here);
    commit(here);
    // NATS sends this instance its own change before the other instance's later one.
    assertThat(other.take()).isEqualTo(here);

    otherInstance.onProfileShareChanged(there);

    assertThat(local.take()).isEqualTo(here);
    assertThat(local.take()).isEqualTo(there);
  }

  @Test
  @DisplayName("Should publish only the committed change when a change before it rolls back")
  void shouldPublishOnlyTheCommittedChangeWhenAChangeBeforeItRollsBack()
      throws InterruptedException {
    var rolledBack = change(ProfileShareStatus.ACTIVE, false);
    var committed = change(ProfileShareStatus.ACTIVE, false);
    var published = NatsTraffic.listen(otherProcess, PROFILE_EVENTS, ProfileEvent.parser());

    transactions.executeWithoutResult(transaction -> {
      events.publishEvent(rolledBack);
      transaction.setRollbackOnly();
    });
    commit(committed);

    assertThat(published.through(profileEvent(serverInstance.id(), activeShareOf(committed))))
        .extracting(event -> event.getProfileShareChanged().getShareId())
        .isNotEmpty()
        .doesNotContain(rolledBack.share().shareId().toString());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unreadableFacts")
  @DisplayName(
      "Should deliver only the next change when another process names a fact that this instance"
          + " does not know")
  void shouldDeliverOnlyTheNextChangeWhenAnotherProcessNamesAFactThisInstanceDoesNotKnow(
      String fact, ProfileShareChanged.Builder unreadable) {
    var known = change(ProfileShareStatus.ACTIVE, false);
    var unreadableId = UUID.randomUUID();
    var received =
        recording(
            shareChanges.register().filter(event -> namesAnyOf(event, unreadableId, idOf(known))));

    publish(profileEvent(UUID.randomUUID(), unreadable.setShareId(unreadableId.toString())));
    publish(profileEvent(UUID.randomUUID(), activeShareOf(known)));

    assertThat(received.take()).as("the first change after an unknown %s", fact).isEqualTo(known);
  }

  static Stream<Arguments> unreadableFacts() {
    var readable = activeShareOf(change(ProfileShareStatus.ACTIVE, false)).build();
    return Stream.of(
        Arguments.of("newer status", readable.toBuilder().setStatusValue(99)),
        Arguments.of("missing status", readable.toBuilder().clearStatus()),
        Arguments.of("newer liveness", readable.toBuilder().setLivenessBeforeValue(99)),
        Arguments.of("missing liveness", readable.toBuilder().clearLivenessBefore()),
        Arguments.of("newer kind of change", readable.toBuilder().setKindValue(99)),
        Arguments.of("missing kind of change", readable.toBuilder().clearKind()));
  }

  private void commit(ProfileShareChangedEvent change) {
    transactions.executeWithoutResult(_ -> events.publishEvent(change));
  }

  private void publish(ProfileEvent event) {
    otherProcess.publish(PROFILE_EVENTS, event.toByteArray());
  }

  private void awaitReceiving(SubscriptionBroadcaster<ProfileShareChangedEvent> receiving) {
    var probe = change(ProfileShareStatus.ACTIVE, false);
    var probed = recording(receiving, probe);
    var message = profileEvent(UUID.randomUUID(), activeShareOf(probe)).toByteArray();
    NatsTraffic.publishUntil(otherProcess, PROFILE_EVENTS, message, probed::hasValues);
  }

  private static KeyedSubscriptionBroadcaster<UUID, WatchStateChange> unusedWatchStateChanges() {
    return KeyedSubscriptionBroadcaster.<UUID, WatchStateChange>builder()
        .field("watchStateChanged")
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(Schedulers.immediate())
        .operationBuffer(1)
        .build();
  }

  private GraphQlTransportWsTestClient subscribedAs(AuthTestSupport.TestIdentity viewer) {
    var activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    var before = activeSubscriptions.count(FIELD);
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.accountBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        SHARES,
        """
        subscription {
          profileShareChanged {
            shareId
            share {
              __typename
              ... on ProfileShare { id status profile { name } }
              ... on RemovedProfileShare { shareId }
            }
          }
        }
        """);
    activeSubscriptions.awaitCount(FIELD, (int) before + 1);
    return socket;
  }

  private static JsonNode next(GraphQlTransportWsTestClient socket) {
    var message = socket.nextMessageFor(SHARES);
    assertThat(message.path("type").asString()).as("%s", message).isEqualTo("next");
    assertThat(message.path("payload").has("errors")).as("errors in %s", message).isFalse();
    return message.at("/payload/data/profileShareChanged");
  }

  private RecordingSubscriber<ProfileShareChangedEvent> recording(
      SubscriptionBroadcaster<ProfileShareChangedEvent> broadcaster,
      ProfileShareChangedEvent... expected) {
    var ids = Stream.of(expected).map(ProfileShareEventBridgeIT::idOf).toArray(UUID[]::new);
    return recording(broadcaster.register().filter(event -> namesAnyOf(event, ids)));
  }

  private RecordingSubscriber<ProfileShareChangedEvent> recording(
      Flux<ProfileShareChangedEvent> changes) {
    var subscriber = new RecordingSubscriber<ProfileShareChangedEvent>(Long.MAX_VALUE);
    changes.subscribe(subscriber);
    recordings.add(subscriber);
    return subscriber;
  }

  private static boolean namesAnyOf(ProfileShareChangedEvent event, UUID... shareIds) {
    return List.of(shareIds).contains(idOf(event));
  }

  private static UUID idOf(ProfileShareChangedEvent event) {
    return event.share().shareId();
  }

  private static ProfileShareChangedEvent liveChange(ProfileHouseholdShare share) {
    return new ProfileShareChangedEvent(ChangedShare.of(share), true);
  }

  private static ProfileShareChangedEvent change(ProfileShareStatus status, boolean removal) {
    var share =
        ChangedShare.builder()
            .shareId(UUID.randomUUID())
            .profileId(UUID.randomUUID())
            .householdId(UUID.randomUUID())
            .status(status)
            .build();
    return new ProfileShareChangedEvent(share, status.isLive(), removal);
  }

  private static ProfileShareChanged.Builder activeShareOf(ProfileShareChangedEvent change) {
    return ProfileShareChanged.newBuilder()
        .setShareId(change.share().shareId().toString())
        .setProfileId(change.share().profileId().toString())
        .setHouseholdId(change.share().householdId().toString())
        .setStatus(ShareStatus.SHARE_STATUS_ACTIVE)
        .setLivenessBefore(ShareLiveness.SHARE_LIVENESS_LIVE)
        .setKind(ShareChangeKind.SHARE_CHANGE_KIND_STORED);
  }

  private static ProfileEvent profileEvent(
      UUID serverInstanceId, ProfileShareChanged.Builder changed) {
    return ProfileEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setProfileShareChanged(changed)
        .build();
  }

  private AuthTestSupport.TestIdentity identity() {
    var identity = auth.createIdentity();
    identities.add(identity);
    return identity;
  }

  private Profile managedProfile() {
    return transactions.execute(_ -> {
      var managed =
          profiles.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(manager.household().getId())
                  .build());
      managers.saveAndFlush(
          ProfileManager.builder()
              .accountId(manager.account().getId())
              .profileId(managed.getId())
              .build());
      return managed;
    });
  }

  private ProfileHouseholdShare activeShare(AuthTestSupport.TestIdentity target) {
    return stored(shareInto(target).status(ProfileShareStatus.ACTIVE).build());
  }

  private ProfileHouseholdShare endedShare(AuthTestSupport.TestIdentity target) {
    return stored(
        shareInto(target).status(ProfileShareStatus.ENDED).endedAt(Instant.now()).build());
  }

  private ProfileHouseholdShare.ProfileHouseholdShareBuilder<?, ?> shareInto(
      AuthTestSupport.TestIdentity target) {
    return ProfileHouseholdShare.builder()
        .profileId(profile.getId())
        .householdId(target.household().getId());
  }

  /** Stores the share without announcing it. */
  private ProfileHouseholdShare stored(ProfileHouseholdShare share) {
    return transactions.execute(_ -> shares.saveAndFlush(share));
  }
}
