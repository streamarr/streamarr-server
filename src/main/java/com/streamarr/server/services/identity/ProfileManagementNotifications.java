package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ManagerInvitationAction;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.RequestAnswer;
import com.streamarr.server.domain.notification.RequestResolution;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.services.events.auth.ProfileManagerInvitationChangedEvent;
import com.streamarr.server.services.events.notification.ProfileManagementNotificationKinds;
import com.streamarr.server.services.events.notification.ProfileManagementRemovedSnapshot;
import com.streamarr.server.services.events.notification.ProfileManagerInvitationAnswer;
import com.streamarr.server.services.events.notification.ProfileManagerInvitationAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileManagerInvitationReceivedSnapshot;
import com.streamarr.server.services.events.notification.ResolveRequestsEvent;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Tells the Accounts concerned about manager invitations, their answers and removed managers (ADR
 * 0063 §The Profile management kinds), inside the write's transaction. An invitation names only an
 * Account that may accept, and only a manager invites, so the Account that acted is never told.
 */
@Component
@RequiredArgsConstructor
class ProfileManagementNotifications {

  private final ProfileRepository profileRepository;
  private final ApplicationEventPublisher events;

  @EventListener
  public void onProfileManagerInvitationChanged(ProfileManagerInvitationChangedEvent change) {
    switch (change.action()) {
      case ManagerInvitationAction.Issued() -> tellReceived(change);
      case ManagerInvitationAction.Answered _ -> answer(change);
      case ManagerInvitationAction.Canceled _,
          ManagerInvitationAction.StoppedWaiting _,
          ManagerInvitationAction.InvalidatedForItsAccount _ ->
          resolveRequest(change);
    }
  }

  /**
   * Tells the Account whose direct management of a Profile someone else removed, with the Profile's
   * name as the removal finds it. The caller holds the Profile's lock until the removal commits. A
   * ServerAdmin that removes its own management acted itself, so it is not told.
   */
  void managementRemoved(ManagementRemoval removal) {
    events.publishEvent(
        TellNotificationEvent.builder()
            .kind(ProfileManagementNotificationKinds.PROFILE_MANAGEMENT_REMOVED)
            .subject(SubjectReference.profile(removal.profileId()))
            .recipients(
                Stream.of(removal.managerAccountId())
                    .filter(manager -> !manager.equals(removal.removedBy()))
                    .map(RecipientReference::account)
                    .collect(Collectors.toSet()))
            .snapshot(new ProfileManagementRemovedSnapshot(profileNameOf(removal.profileId())))
            .at(removal.at())
            .build());
  }

  // Every invitation is told, with the Profile's name read under the invite's lock on the Profile,
  // whether or not it names an Account, so an invitation that nobody may accept runs the same
  // statements as any other and says nothing of who has an Account (ADR 0024).
  private void tellReceived(ProfileManagerInvitationChangedEvent change) {
    var invitation = change.invitation();
    events.publishEvent(
        TellNotificationEvent.builder()
            .kind(ProfileManagementNotificationKinds.PROFILE_MANAGER_INVITATION_RECEIVED)
            .subject(SubjectReference.profileManagerInvitation(invitation.invitationId()))
            .recipients(
                invitation.recipientAccountId().stream()
                    .map(RecipientReference::account)
                    .collect(Collectors.toSet()))
            .snapshot(
                new ProfileManagerInvitationReceivedSnapshot(
                    profileNameOf(invitation.profileId()), Optional.empty()))
            .at(change.changedAt())
            .subjectExpiresAt(Optional.of(invitation.expiresAt()))
            .build());
  }

  // Every write after the issue resolves the request as the status it left the invitation in says,
  // at the instant the write recorded, whether or not the invitation names an Account. A request
  // that an earlier write resolved stays as that write left it.
  private void resolveRequest(ProfileManagerInvitationChangedEvent change) {
    var invitation = change.invitation();
    var resolved = Resolution.of(invitation.status());
    events.publishEvent(
        ResolveRequestsEvent.builder()
            .kind(ProfileManagementNotificationKinds.PROFILE_MANAGER_INVITATION_RECEIVED)
            .subject(SubjectReference.profileManagerInvitation(invitation.invitationId()))
            .resolution(resolved.resolution())
            .answer(resolved.answer().<RequestAnswer>map(answer -> answer))
            .at(change.changedAt())
            .build());
  }

  // The answer resolves the request and tells the Account that issued the invitation, which still
  // manages the Profile: a manager who leaves it invalidates the invitations it sent while they
  // wait, and an acceptance that finds the inviter gone invalidates the invitation instead.
  private void answer(ProfileManagerInvitationChangedEvent change) {
    resolveRequest(change);
    Resolution.of(change.invitation().status())
        .answer()
        .ifPresent(answer -> tellAnswer(change, answer));
  }

  private void tellAnswer(
      ProfileManagerInvitationChangedEvent change, ProfileManagerInvitationAnswer answer) {
    var invitation = change.invitation();
    events.publishEvent(
        TellNotificationEvent.builder()
            .kind(ProfileManagementNotificationKinds.PROFILE_MANAGER_INVITATION_ANSWERED)
            .subject(SubjectReference.profileManagerInvitation(invitation.invitationId()))
            .recipients(Set.of(RecipientReference.account(invitation.inviterAccountId())))
            .snapshot(
                new ProfileManagerInvitationAnsweredSnapshot(
                    profileNameOf(invitation.profileId()), answer))
            .at(change.changedAt())
            .build());
  }

  private String profileNameOf(UUID profileId) {
    return profileRepository
        .findNameById(profileId)
        .orElseThrow(
            () -> new IllegalStateException("The Profile %s does not exist".formatted(profileId)));
  }

  /** One Account's direct management of a Profile, removed by an Account at an instant. */
  @Builder
  record ManagementRemoval(
      @NonNull UUID profileId,
      @NonNull UUID managerAccountId,
      @NonNull UUID removedBy,
      @NonNull Instant at) {}

  /** How an invitation's request resolves from the status a write after the issue left. */
  private record Resolution(
      RequestResolution resolution, Optional<ProfileManagerInvitationAnswer> answer) {

    // A write after the issue leaves an invitation pending only when it invalidates the invitation
    // for its Account alone, which may no longer answer it although the Profile's managers still
    // read it as waiting.
    static Resolution of(ProfileManagerInvitationStatus status) {
      return switch (status) {
        case ACCEPTED -> decided(ProfileManagerInvitationAnswer.ACCEPTED);
        case DECLINED -> decided(ProfileManagerInvitationAnswer.DECLINED);
        case CANCELED, INVALIDATED, PENDING -> unanswered(RequestResolution.WITHDRAWN);
        case EXPIRED -> unanswered(RequestResolution.EXPIRED);
      };
    }

    private static Resolution decided(ProfileManagerInvitationAnswer answer) {
      return new Resolution(RequestResolution.DECIDED, Optional.of(answer));
    }

    private static Resolution unanswered(RequestResolution resolution) {
      return new Resolution(resolution, Optional.empty());
    }
  }
}
