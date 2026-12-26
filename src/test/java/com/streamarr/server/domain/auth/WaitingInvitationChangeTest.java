package com.streamarr.server.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Waiting Invitation Change Tests")
class WaitingInvitationChangeTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("changesThatEveryReaderSees")
  @DisplayName("Should change every reader's list when the invitation starts or stops waiting")
  void shouldChangeEveryReadersListWhenTheInvitationStartsOrStopsWaiting(
      ManagerInvitationAction action) {
    var invitation = invitation(ProfileManagerInvitationStatus.PENDING);

    assertThat(WaitingInvitationChange.of(invitation, action))
        .contains(
            new WaitingInvitationChange(
                invitation.profileId(),
                invitation.invitationId(),
                Readers.MANAGERS_AND_SERVER_ADMINS));
  }

  static Stream<ManagerInvitationAction> changesThatEveryReaderSees() {
    return Stream.of(
        new ManagerInvitationAction.Issued(),
        new ManagerInvitationAction.Answered(UUID.randomUUID()),
        new ManagerInvitationAction.Canceled(UUID.randomUUID()),
        new ManagerInvitationAction.StoppedWaiting());
  }

  @Test
  @DisplayName(
      "Should change only the ServerAdmins' list when the invitation ends for its Account alone")
  void shouldChangeOnlyTheServerAdminsListWhenTheInvitationEndsForItsAccountAlone() {
    var invitation = invitation(ProfileManagerInvitationStatus.PENDING);

    assertThat(
            WaitingInvitationChange.of(
                invitation, new ManagerInvitationAction.InvalidatedForItsAccount()))
        .map(WaitingInvitationChange::readers)
        .contains(Readers.SERVER_ADMINS);
  }

  @Test
  @DisplayName("Should change nobody's list when the server stores that the invitation expired")
  void shouldChangeNobodysListWhenTheServerStoresThatTheInvitationExpired() {
    var expired = invitation(ProfileManagerInvitationStatus.EXPIRED);

    assertThat(WaitingInvitationChange.of(expired, new ManagerInvitationAction.StoppedWaiting()))
        .isEmpty();
  }

  private static ChangedManagerInvitation invitation(ProfileManagerInvitationStatus status) {
    return ChangedManagerInvitation.builder()
        .invitationId(UUID.randomUUID())
        .profileId(UUID.randomUUID())
        .inviterAccountId(UUID.randomUUID())
        .recipientAccountId(Optional.empty())
        .status(status)
        .expiresAt(Instant.parse("2026-12-26T12:00:00Z"))
        .build();
  }
}
