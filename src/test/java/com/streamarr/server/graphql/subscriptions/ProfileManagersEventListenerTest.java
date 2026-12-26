package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.ChangedManagerInvitation;
import com.streamarr.server.domain.auth.InvitationListReader;
import com.streamarr.server.domain.auth.ManagerInvitationAction;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileManagerInvitationChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@DisplayName("Profile Managers Event Listener Tests")
class ProfileManagersEventListenerTest {

  private static final Instant NOW = Instant.parse("2026-12-26T12:00:00Z");

  private final UUID profileId = UUID.randomUUID();
  private final KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent> managers =
      broadcaster("profileManagerChanged");
  private final KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
      invitations = broadcaster("managerInvitationChanged");
  private final ProfileManagersEventListener listener =
      new ProfileManagersEventListener(managers, invitations);

  @Test
  @DisplayName("Should pass a manager's change only to operations of its Profile when it commits")
  void shouldPassAManagersChangeOnlyToOperationsOfItsProfileWhenItCommits() {
    var ofTheProfile = received(managers, profileId);
    var ofAnother = received(managers, UUID.randomUUID());
    var change = new ProfileManagerChangedEvent(profileId, UUID.randomUUID());

    listener.onProfileManagerChanged(change);

    assertThat(ofTheProfile).containsExactly(change);
    assertThat(ofAnother).isEmpty();
  }

  @Test
  @DisplayName(
      "Should pass an invitation's change only to operations of its Profile when it commits")
  void shouldPassAnInvitationsChangeOnlyToOperationsOfItsProfileWhenItCommits() {
    var toItsManagers = received(invitations, readBy(InvitationListReader.MANAGER));
    var toServerAdmins = received(invitations, readBy(InvitationListReader.SERVER_ADMIN));
    var ofAnother =
        received(
            invitations,
            new ManagerInvitationAudience(UUID.randomUUID(), InvitationListReader.SERVER_ADMIN));
    var invitation = invitation(ProfileManagerInvitationStatus.PENDING);

    listener.onManagerInvitationChanged(
        new ProfileManagerInvitationChangedEvent(
            invitation, new ManagerInvitationAction.Issued(), NOW));

    var change =
        new WaitingInvitationChange(
            profileId, invitation.invitationId(), Readers.MANAGERS_AND_SERVER_ADMINS);
    assertThat(toItsManagers).containsExactly(change);
    assertThat(toServerAdmins).containsExactly(change);
    assertThat(ofAnother).isEmpty();
  }

  @Test
  @DisplayName(
      "Should pass an invitation's change only to ServerAdmins when it still waits to the managers")
  void shouldPassAnInvitationsChangeOnlyToServerAdminsWhenItStillWaitsToTheManagers() {
    var toItsManagers = received(invitations, readBy(InvitationListReader.MANAGER));
    var toServerAdmins = received(invitations, readBy(InvitationListReader.SERVER_ADMIN));
    var invitation = invitation(ProfileManagerInvitationStatus.PENDING);

    listener.onManagerInvitationChanged(
        new ProfileManagerInvitationChangedEvent(
            invitation, new ManagerInvitationAction.InvalidatedForItsAccount(), NOW));

    assertThat(toItsManagers).isEmpty();
    assertThat(toServerAdmins)
        .containsExactly(
            new WaitingInvitationChange(
                profileId, invitation.invitationId(), Readers.SERVER_ADMINS));
  }

  @Test
  @DisplayName("Should pass nothing on when the server stores that an invitation expired")
  void shouldPassNothingOnWhenTheServerStoresThatAnInvitationExpired() {
    var received = received(invitations, readBy(InvitationListReader.SERVER_ADMIN));

    listener.onManagerInvitationChanged(
        new ProfileManagerInvitationChangedEvent(
            invitation(ProfileManagerInvitationStatus.EXPIRED),
            new ManagerInvitationAction.StoppedWaiting(),
            NOW));

    assertThat(received).isEmpty();
  }

  private ManagerInvitationAudience readBy(InvitationListReader reader) {
    return new ManagerInvitationAudience(profileId, reader);
  }

  private ChangedManagerInvitation invitation(ProfileManagerInvitationStatus status) {
    return ChangedManagerInvitation.builder()
        .invitationId(UUID.randomUUID())
        .profileId(profileId)
        .inviterAccountId(UUID.randomUUID())
        .recipientAccountId(Optional.empty())
        .status(status)
        .expiresAt(NOW)
        .build();
  }

  private static <K, T> List<T> received(KeyedSubscriptionBroadcaster<K, T> changes, K key) {
    var received = new CopyOnWriteArrayList<T>();
    changes.register(key).subscribe(received::add);
    return received;
  }

  private static <K, T> KeyedSubscriptionBroadcaster<K, T> broadcaster(String field) {
    return KeyedSubscriptionBroadcaster.<K, T>builder()
        .field(field)
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(Schedulers.immediate())
        .operationBuffer(4)
        .build();
  }
}
