package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AccountRemovalConflictException;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.AccountTransferLockCommand;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.DeviceRegistrationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerLifecycle;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Removes an Account from a Household, by move or deletion, inside the caller's transaction.
 * Callers own the guards, authorization and audit record; the deferred invariants judge the result.
 */
@Component
@RequiredArgsConstructor
class AccountRemoval {

  private static final String PROFILE_DELETED = "Profile deleted";
  private static final String PROFILE_TRANSFERRED = "Profile transferred";

  private final UserAccountRepository userAccountRepository;
  private final ProfileRepository profileRepository;
  private final ProfileHouseholdShareRepository shareRepository;
  private final ProfileShareLifecycle shareLifecycle;
  private final NotificationDismissals notificationDismissals;
  private final ProfileManagerLifecycle managerLifecycle;
  private final ProfileManagerInvitationLifecycle managerInvitationLifecycle;
  private final AccountInvitationRepository accountInvitationRepository;
  private final PasswordResetCodeRepository passwordResetCodeRepository;
  private final AuthSessionRepository authSessionRepository;
  private final DeviceRegistrationLifecycle registrationLifecycle;
  private final Clock clock;
  private final ShareCodeIssuerAuthority shareCodeIssuers;

  /**
   * Moves the Account and its Personal Profile inside the caller's transaction; throws if either
   * required row change fails so the caller rolls back the entire operation.
   */
  void move(Transfer transfer) {
    var sourceHouseholdId = transfer.sourceHouseholdId();
    var profileId = transfer.profileId();
    var destinationHouseholdId = transfer.destinationHouseholdId();
    var now = transfer.now();
    profileRepository.lockById(profileId);
    var destinationRole = destinationRole(destinationHouseholdId);
    if (!userAccountRepository.tryTransfer(
        transfer.accountId(), sourceHouseholdId, destinationHouseholdId, destinationRole)) {
      throw new AccountRemovalConflictException();
    }

    notificationDismissals.accountLeftHousehold(transfer.accountId(), sourceHouseholdId, now);
    profileRepository.rehomePersonalProfile(profileId, sourceHouseholdId, destinationHouseholdId);
    userAccountRepository.lockSharesAndSessions(
        AccountTransferLockCommand.builder()
            .accountId(transfer.accountId())
            .personalProfileId(profileId)
            .sourceHouseholdId(sourceHouseholdId)
            .destinationHouseholdId(destinationHouseholdId)
            .sourceHouseholdAccess(transfer.sourceHouseholdAccess())
            .build());
    shareLifecycle.announceMove(profileId, sourceHouseholdId, destinationHouseholdId);

    updateSourceHouseholdAccess(transfer);
    shareLifecycle.ensureActiveMembershipShare(profileId, destinationHouseholdId, now);
    invalidateWaitingProposalsOfMovedProfile(profileId);
    shareCodeIssuers.afterIssuerChanged(transfer.accountId(), now);
    profileRepository.lockProfileTransitionAcrossHouseholds(
        profileId, List.of(sourceHouseholdId, destinationHouseholdId));
  }

  // Runs after the destination share is in place: a waiting share request to the destination became
  // it. The time is read after any wait above, so what ran out meanwhile is stored as expired.
  private void invalidateWaitingProposalsOfMovedProfile(UUID profileId) {
    var now = clock.instant();
    managerInvitationLifecycle.invalidatePendingByProfileId(profileId, PROFILE_TRANSFERRED, now);
    shareLifecycle.invalidatePendingByProfileId(profileId, PROFILE_TRANSFERRED, now);
  }

  private HouseholdRole destinationRole(UUID householdId) {
    if (userAccountRepository.findByHouseholdId(householdId).isEmpty()) {
      return HouseholdRole.ADMIN;
    }

    return HouseholdRole.MEMBER;
  }

  private void updateSourceHouseholdAccess(Transfer transfer) {
    if (transfer.sourceHouseholdAccess() == SourceHouseholdAccess.END) {
      endSourceHouseholdAccess(transfer);
      return;
    }

    var profileId = transfer.profileId();
    var sourceHouseholdId = transfer.sourceHouseholdId();
    shareLifecycle.convertMembershipShareToOrdinaryShare(profileId, sourceHouseholdId);
    authSessionRepository.clearProfileSelectionFromLiveSessions(profileId, sourceHouseholdId);
  }

  /**
   * Deletes the Account and completes its chosen Personal Profile disposition inside the caller's
   * transaction; throws if a required row change fails. No final-Account guard.
   */
  void erase(Deletion deletion) {
    var account = deletion.account();
    var now = deletion.now();
    lockRows(deletion);
    registrationLifecycle.revokeAllByAccount(account.getId(), "Account deleted", now);
    authSessionRepository.revokeAllForAccount(
        account.getId(), SessionRevocationReason.ADMIN_REVOCATION, now);
    accountInvitationRepository.invalidatePendingInvitationsIssuedBy(
        account.getId(), "issuer deleted", now);
    passwordResetCodeRepository.invalidatePendingPasswordResetCodesIssuedBy(
        account.getId(), "issuer deleted", now);
    // Each time is read after any wait above. An invitation that ran out meanwhile is stored as
    // expired; a share request that did stays as it is until the expiry sweep stores EXPIRED on it.
    managerInvitationLifecycle.invalidatePendingForItsAccount(
        account.getId(), "recipient deleted", clock.instant());
    managerInvitationLifecycle.invalidatePendingInvitedBy(
        account.getId(), "inviting manager deleted", clock.instant());
    shareLifecycle.invalidatePendingRequestedBy(
        account.getId(), "requester's Account was deleted", clock.instant());
    shareCodeIssuers.beforeIssuerDeleted(account.getId(), now);

    switch (deletion.profileDisposition()) {
      case ErasePersonalProfile() -> {
        deleteAccountRow(account);
        deleteProfile(account.getPersonalProfileId(), now);
      }
      case PreservePersonalProfile(var managerId, var destinationHouseholdId) ->
          preserveProfile(deletion, managerId, destinationHouseholdId);
    }
  }

  private void lockRows(Deletion deletion) {
    var account = deletion.account();
    var profileId = account.getPersonalProfileId();
    switch (deletion.profileDisposition()) {
      case ErasePersonalProfile() -> {
        profileRepository.lockById(profileId);
        userAccountRepository.lockForDeletionWithProfile(account.getId(), profileId);
      }
      case PreservePersonalProfile(var managerId, var destinationHouseholdId) -> {
        profileRepository.lockWithPersonalProfileOf(profileId, managerId);
        // The preserved Profile needs its replacement anchor before the person leaves it behind,
        // and the grant's foreign key checks the manager's Account before this one is locked.
        managerLifecycle.tryGrantDirectManagement(managerId, profileId);
        userAccountRepository.lockForDeletionKeepingProfile(
            account.getId(), profileId, List.of(account.getHouseholdId(), destinationHouseholdId));
      }
    }
  }

  private void preserveProfile(
      Deletion deletion, UUID replacementManagerAccountId, UUID destinationHouseholdId) {
    var account = deletion.account();
    var profileId = account.getPersonalProfileId();
    var sourceHouseholdId = account.getHouseholdId();
    var now = deletion.now();
    // An invitation to the new manager must not outlive the grant (ADR 0024 §Invitations).
    managerInvitationLifecycle.invalidatePendingForItsAccountByProfileId(
        profileId, replacementManagerAccountId, "named Account became a manager", clock.instant());
    shareLifecycle.convertMembershipShareToOrdinaryShare(profileId, sourceHouseholdId);
    announceOwnAccountLeaves(profileId, account.getId());
    deleteAccountRow(account);
    if (sourceHouseholdId.equals(destinationHouseholdId)) {
      return;
    }

    profileRepository.rehomePersonalProfile(profileId, sourceHouseholdId, destinationHouseholdId);
    shareLifecycle.announceMove(profileId, sourceHouseholdId, destinationHouseholdId);
    shareRepository
        .findByProfileIdAndHouseholdIdAndStatus(
            profileId, sourceHouseholdId, ProfileShareStatus.ACTIVE)
        .ifPresent(
            share -> shareLifecycle.tryEndActive(share.getId(), deletion.sourceShareEnding(), now));
    shareLifecycle.ensureActiveMembershipShare(profileId, destinationHouseholdId, now);
    shareLifecycle.convertMembershipShareToOrdinaryShare(profileId, destinationHouseholdId);
    invalidateWaitingProposalsOfMovedProfile(profileId);
  }

  // The Account of a restricted Profile is not one of its managers, so nothing changes for them.
  private void announceOwnAccountLeaves(UUID profileId, UUID accountId) {
    profileRepository
        .findByIdAndReloadFromDatabase(profileId)
        .filter(profile -> !profile.isRestricted())
        .ifPresent(profile -> managerLifecycle.announceOwnAccount(profile.getId(), accountId));
  }

  /** Deletes an unlinked Profile with its selections and pending Profile-bound artifacts. */
  void deleteProfile(UUID profileId, Instant now) {
    // Locked before its shares are read, so none ends unseen before they are announced.
    profileRepository.lockById(profileId);
    accountInvitationRepository.invalidatePendingByProfileId(profileId, PROFILE_DELETED, now);
    // Read after any wait above, so what ran out meanwhile is stored as expired.
    managerInvitationLifecycle.invalidatePendingByProfileId(
        profileId, PROFILE_DELETED, clock.instant());
    shareLifecycle.invalidatePendingByProfileId(profileId, PROFILE_DELETED, clock.instant());
    shareRepository
        .findByProfileIdAndStatus(profileId, ProfileShareStatus.ACTIVE)
        .forEach(share ->
            authSessionRepository.clearProfileSelectionFromLiveSessions(
                profileId, share.getHouseholdId()));
    shareLifecycle.announceDeletionWithProfile(profileId, now);
    notificationDismissals.profileDeleted(profileId);
    profileRepository.deleteById(profileId);
    profileRepository.flush();
  }

  private void endSourceHouseholdAccess(Transfer transfer) {
    var accountId = transfer.accountId();
    var profileId = transfer.profileId();
    var sourceHouseholdId = transfer.sourceHouseholdId();
    var now = transfer.now();
    shareRepository
        .findByProfileIdAndHouseholdIdAndStatus(
            profileId, sourceHouseholdId, ProfileShareStatus.ACTIVE)
        .ifPresent(
            share -> shareLifecycle.tryEndActive(share.getId(), transfer.sourceShareEnding(), now));
    authSessionRepository.clearProfileSelectionFromLiveSessions(profileId, sourceHouseholdId);
    authSessionRepository.clearHouseholdContextFromAccountSessions(accountId, sourceHouseholdId);
    registrationLifecycle.revokeAllByAccountAndHousehold(
        accountId, sourceHouseholdId, "old Household access ended", now);
  }

  private void deleteAccountRow(UserAccount account) {
    managerLifecycle.announceDeletionWithAccount(account.getId());
    if (!userAccountRepository.tryDelete(account.getId(), account.getHouseholdId())) {
      throw new AccountRemovalConflictException();
    }

    notificationDismissals.recipientDeleted(account.getId());
  }

  /**
   * One Account's move. {@code sourceShareEnding} says how the share of its Personal Profile into
   * the source Household ends when the move ends it.
   */
  @Builder
  record Transfer(
      @NonNull UUID accountId,
      @NonNull UUID sourceHouseholdId,
      @NonNull UUID profileId,
      @NonNull UUID destinationHouseholdId,
      @NonNull SourceHouseholdAccess sourceHouseholdAccess,
      @NonNull ShareAction.Ending sourceShareEnding,
      @NonNull Instant now) {}

  /**
   * One Account's deletion. {@code sourceShareEnding} says how the share of a preserved Personal
   * Profile into the source Household ends when the Profile moves to another Household.
   */
  @Builder
  record Deletion(
      @NonNull UserAccount account,
      @NonNull ProfileDisposition profileDisposition,
      @NonNull ShareAction.Ending sourceShareEnding,
      @NonNull Instant now) {}

  sealed interface ProfileDisposition permits ErasePersonalProfile, PreservePersonalProfile {}

  record ErasePersonalProfile() implements ProfileDisposition {}

  record PreservePersonalProfile(
      @NonNull UUID replacementManagerAccountId, @NonNull UUID destinationHouseholdId)
      implements ProfileDisposition {}
}
