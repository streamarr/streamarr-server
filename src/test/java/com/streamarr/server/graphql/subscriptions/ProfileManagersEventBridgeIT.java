package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ManagerInvitationChanged;
import com.streamarr.profile.v1.ManagerInvitationReaders;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.ProfileManagerChanged;
import com.streamarr.server.domain.auth.ChangedManagerInvitation;
import com.streamarr.server.domain.auth.InvitationListReader;
import com.streamarr.server.domain.auth.ManagerInvitationAction;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.repositories.LibraryItemScopeRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileManagerInvitationChangedEvent;
import com.streamarr.server.services.library.LibraryItemChangeListener;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;

/** A change of a Profile's managers or invitations reaches the open lists of every instance. */
@Tag("IntegrationTest")
@DisplayName("Profile Managers Event Bridge Integration Tests")
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileManagersEventBridgeIT extends AbstractManagerListsIntegrationTest {

  private static final String PROFILE_EVENTS = "streamarr.profile.events";

  @Autowired private ProfileManagerRepository managers;
  @Autowired private LibraryItemScopeRepository itemScopes;
  @Autowired private ProfileShareEventListener shareChanges;

  @Autowired private KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> managerChanges;

  @Autowired
  private KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
      invitationChanges;

  @Autowired private ServerInstance serverInstance;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactions;

  private final List<Disposable> recordings = new ArrayList<>();
  private final KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> otherManagerChanges =
      broadcaster(MANAGERS);
  private final KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
      otherInvitationChanges = broadcaster(INVITATIONS);
  private NatsMessaging otherNats;
  private ProfileEventBridge otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    var natsServer = NatsServerContainer.shared();
    otherNats = new NatsMessaging(new NatsProperties(natsServer.url()));
    otherInstance =
        ProfileEventBridge.builder()
            .nats(otherNats)
            .serverInstance(new ServerInstance())
            .watchStates(
                new WatchStateEventListener(
                    ProfileManagersEventBridgeIT.<UUID, WatchStateChange>broadcaster(
                        "watchStateChanged")))
            .libraryItemChanges(new LibraryItemChangeListener(itemScopes, _ -> {}))
            .shareChanges(shareChanges)
            .managerChanges(
                new ProfileManagersEventListener(otherManagerChanges, otherInvitationChanges))
            .build();
    otherNats.start();
    otherProcess = natsServer.connect();
    awaitReceiving(invitationChanges);
    awaitReceiving(otherInvitationChanges);
  }

  @AfterEach
  void disconnectTheOtherServerInstance() throws InterruptedException {
    recordings.forEach(Disposable::dispose);
    otherNats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should deliver the manager's removal to an open list when another server instance removes"
          + " them")
  void shouldDeliverTheManagersRemovalToAnOpenListWhenAnotherServerInstanceRemovesThem() {
    var miasPage = openedBy(mia);
    transactions.executeWithoutResult(
        _ -> managers.tryRevokeDirectManagement(noah.account().getId(), alex.getId()));

    otherInstance.onProfileManagerChanged(
        new ProfileManagerChangedEvent(alex.getId(), noah.account().getId()));

    assertGone(nextManager(miasPage), noah.account().getId());
  }

  @Test
  @DisplayName(
      "Should give another server instance each change when managers and invitations change here")
  void shouldGiveAnotherServerInstanceEachChangeWhenManagersAndInvitationsChangeHere() {
    var receivedManagers = recording(otherManagerChanges, alex.getId());
    var receivedInvitations = recording(otherInvitationChanges, readByServerAdmins(alex.getId()));

    var invitationId = UUID.fromString(invite(noah, addressOfNobody()));
    stopManaging(noah);

    var changed =
        new WaitingInvitationChange(alex.getId(), invitationId, Readers.MANAGERS_AND_SERVER_ADMINS);
    assertThat(receivedManagers.take())
        .isEqualTo(new ProfileManagerChangedEvent(alex.getId(), noah.account().getId()));
    assertThat(receivedInvitations.take()).as("the invitation sent").isEqualTo(changed);
    assertThat(receivedInvitations.take()).as("the invitation withdrawn").isEqualTo(changed);
  }

  @Test
  @DisplayName("Should name the Account and the Profile in a Passport when a manager changes")
  void shouldNameTheAccountAndTheProfileInAPassportWhenAManagerChanges()
      throws InterruptedException {
    var published = NatsTraffic.listen(otherProcess, PROFILE_EVENTS, ProfileEvent.parser());

    stopManaging(noah);

    var passport =
        Passport.newBuilder()
            .setAccountId(noah.account().getId().toString())
            .setProfileId(alex.getId().toString());
    var named =
        ProfileEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setProfileManagerChanged(ProfileManagerChanged.newBuilder().setPassport(passport))
            .build();
    assertThat(published.through(named)).endsWith(named);
  }

  @Test
  @DisplayName(
      "Should give another server instance only what a list shows when invitations end or expire")
  void shouldGiveAnotherServerInstanceOnlyWhatAListShowsWhenInvitationsEndOrExpire() {
    var profileId = UUID.randomUUID();
    var received = recording(otherInvitationChanges, readByServerAdmins(profileId));
    var expired = changed(profileId, ProfileManagerInvitationStatus.EXPIRED);
    var ended = changed(profileId, ProfileManagerInvitationStatus.PENDING);

    commit(expired, new ManagerInvitationAction.StoppedWaiting());
    commit(ended, new ManagerInvitationAction.InvalidatedForItsAccount());

    assertThat(received.take())
        .isEqualTo(
            new WaitingInvitationChange(profileId, ended.invitationId(), Readers.SERVER_ADMINS));
  }

  @Test
  @DisplayName("Should give another server instance nothing when a change rolls back")
  void shouldGiveAnotherServerInstanceNothingWhenAChangeRollsBack() {
    var profileId = UUID.randomUUID();
    var received = recording(otherManagerChanges, profileId);
    var rolledBack = new ProfileManagerChangedEvent(profileId, UUID.randomUUID());
    var committed = new ProfileManagerChangedEvent(profileId, UUID.randomUUID());

    transactions.executeWithoutResult(transaction -> {
      events.publishEvent(rolledBack);
      transaction.setRollbackOnly();
    });
    transactions.executeWithoutResult(_ -> events.publishEvent(committed));

    assertThat(received.take()).isEqualTo(committed);
  }

  @Test
  @DisplayName("Should give no server instance an invitation's change when the change rolls back")
  void shouldGiveNoServerInstanceAnInvitationsChangeWhenTheChangeRollsBack() {
    var profileId = UUID.randomUUID();
    var receivedHere = recording(invitationChanges, readByServerAdmins(profileId));
    var receivedThere = recording(otherInvitationChanges, readByServerAdmins(profileId));
    var rolledBack = changed(profileId, ProfileManagerInvitationStatus.PENDING);
    var committed = changed(profileId, ProfileManagerInvitationStatus.PENDING);

    transactions.executeWithoutResult(transaction -> {
      events.publishEvent(event(rolledBack, new ManagerInvitationAction.StoppedWaiting()));
      transaction.setRollbackOnly();
    });
    commit(committed, new ManagerInvitationAction.StoppedWaiting());

    assertThat(receivedHere.take().invitationId()).isEqualTo(committed.invitationId());
    assertThat(receivedThere.take().invitationId()).isEqualTo(committed.invitationId());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unreadableChanges")
  @DisplayName(
      "Should deliver only the next change when another process names readers that this instance"
          + " does not know")
  void shouldDeliverOnlyTheNextChangeWhenAnotherProcessNamesReadersThisInstanceDoesNotKnow(
      String fact, ManagerInvitationChanged.Builder unreadable) {
    var known =
        new WaitingInvitationChange(UUID.randomUUID(), UUID.randomUUID(), Readers.SERVER_ADMINS);
    var received = recording(invitationChanges, readByServerAdmins(known.profileId()));

    publish(unreadable.setProfileId(known.profileId().toString()));
    publish(
        invitationChanged(known.profileId(), known.invitationId())
            .setReaders(ManagerInvitationReaders.MANAGER_INVITATION_READERS_SERVER_ADMINS));

    assertThat(received.take()).as("the first change after %s", fact).isEqualTo(known);
  }

  static Stream<Arguments> unreadableChanges() {
    return Stream.of(
        Arguments.of(
            "newer readers",
            invitationChanged(UUID.randomUUID(), UUID.randomUUID()).setReadersValue(99)),
        Arguments.of("missing readers", invitationChanged(UUID.randomUUID(), UUID.randomUUID())));
  }

  private void commit(ChangedManagerInvitation invitation, ManagerInvitationAction action) {
    transactions.executeWithoutResult(_ -> events.publishEvent(event(invitation, action)));
  }

  private static ProfileManagerInvitationChangedEvent event(
      ChangedManagerInvitation invitation, ManagerInvitationAction action) {
    return new ProfileManagerInvitationChangedEvent(invitation, action, Instant.now());
  }

  private static ChangedManagerInvitation changed(
      UUID profileId, ProfileManagerInvitationStatus status) {
    return ChangedManagerInvitation.builder()
        .invitationId(UUID.randomUUID())
        .profileId(profileId)
        .inviterAccountId(UUID.randomUUID())
        .recipientAccountId(Optional.empty())
        .status(status)
        .expiresAt(Instant.now())
        .build();
  }

  private void publish(ManagerInvitationChanged.Builder changed) {
    otherProcess.publish(PROFILE_EVENTS, message(changed));
  }

  private static byte[] message(ManagerInvitationChanged.Builder changed) {
    return ProfileEvent.newBuilder()
        .setServerInstanceId(UUID.randomUUID().toString())
        .setManagerInvitationChanged(changed)
        .build()
        .toByteArray();
  }

  private static ManagerInvitationChanged.Builder invitationChanged(
      UUID profileId, UUID invitationId) {
    return ManagerInvitationChanged.newBuilder()
        .setProfileId(profileId.toString())
        .setInvitationId(invitationId.toString());
  }

  private void awaitReceiving(
      KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange> receiving) {
    var profileId = UUID.randomUUID();
    var probed = recording(receiving, readByServerAdmins(profileId));
    var probe =
        invitationChanged(profileId, UUID.randomUUID())
            .setReaders(ManagerInvitationReaders.MANAGER_INVITATION_READERS_SERVER_ADMINS);
    NatsTraffic.publishUntil(otherProcess, PROFILE_EVENTS, message(probe), probed::hasValues);
  }

  private static ManagerInvitationAudience readByServerAdmins(UUID profileId) {
    return new ManagerInvitationAudience(profileId, InvitationListReader.SERVER_ADMIN);
  }

  private <K, T> RecordingSubscriber<T> recording(
      KeyedSubscriptionBroadcaster<K, T> changes, K key) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    changes.register(key).subscribe(subscriber);
    recordings.add(subscriber);
    return subscriber;
  }

  private static <K, T> KeyedSubscriptionBroadcaster<K, T> broadcaster(String field) {
    return KeyedSubscriptionBroadcaster.<K, T>builder()
        .field(field)
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(Schedulers.immediate())
        .operationBuffer(64)
        .build();
  }
}
