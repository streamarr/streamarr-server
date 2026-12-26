package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.auth.ProfileDeletionEvent;
import com.streamarr.server.services.mutation.MutationRejection;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProfileLifecycleService {

  private static final String CHK_ELIGIBLE_MANAGER = "chk_profile_home_anchor";
  private static final String CHK_NAMES_UNIQUE = "chk_household_profile_names_unique";
  private static final String CHK_HOSTING_ADMIN = "chk_hosting_household_retains_eligible_admin";
  private static final String PROFILE_TRANSFERRED = "Profile transferred";
  private static final String PROFILE_DELETED = "Profile deleted";

  private final AuthorizationService authorizationService;
  private final ProfileRepository profileRepository;
  private final UserAccountRepository userAccountRepository;
  private final HouseholdRepository householdRepository;
  private final ProfileManagerRepository profileManagerRepository;
  private final ProfileManagerInvitationLifecycle managerInvitationLifecycle;
  private final AccountInvitationRepository accountInvitationRepository;
  private final ProfileHouseholdShareRepository shareRepository;
  private final ProfileShareLifecycle shareLifecycle;
  private final NotificationDismissals notificationDismissals;
  private final AuthSessionRepository authSessionRepository;
  private final SecurityAuditEventRepository securityAuditEventRepository;
  private final MutationTransactions mutationTransactions;
  private final Clock clock;
  private final ApplicationEventPublisher events;

  public Outcome<Profile, TransferRejections.TransferProfile> transferProfile(
      AuthenticatedIdentity identity, TransferProfileCommand command) {
    Optional<TransferRejections.TransferProfile> refusal =
        AuthorizationRefusal.from(
            authorizationService.decide(identity, new Intent.TransferProfile(command.profileId())),
            AuthorizationRefusal.Response.hiddenUnless(
                () -> mayViewProfile(identity, command.profileId()),
                TransferRejections.ProfileNotFound::new));
    if (refusal.isPresent()) {
      return Outcome.rejected(refusal.get());
    }

    var profile = profileRepository.findById(command.profileId());
    if (profile.isEmpty()) {
      return Outcome.rejected(new TransferRejections.ProfileNotFound());
    }

    if (householdRepository.findById(command.destinationHouseholdId()).isEmpty()) {
      return Outcome.rejected(new TransferRejections.HouseholdNotFound());
    }

    if (command.destinationHouseholdId().equals(profile.get().getHouseholdId())) {
      return Outcome.rejected(new TransferRejections.SameHousehold());
    }

    if (userAccountRepository.findByPersonalProfileId(command.profileId()).isPresent()) {
      // A linked Profile transfers only with its Account.
      return Outcome.rejected(new TransferRejections.ProfileLinked());
    }

    var managerRefusal = localManagerRefusal(command);
    if (managerRefusal.isPresent()) {
      return Outcome.rejected(managerRefusal.get());
    }

    var sourceHouseholdId = profile.get().getHouseholdId();
    var now = clock.instant();
    return mutationTransactions.write(
        () -> {
          lockUnlinkedProfileForTransfer(command.profileId());
          profileManagerRepository.tryGrantDirectManagement(
              command.localManagerAccountId(), command.profileId());
          if (!profileRepository.tryRehome(
              command.profileId(), sourceHouseholdId, command.destinationHouseholdId())) {
            throw new MutationRejection(new TransferRejections.ProfileNotFound());
          }

          shareLifecycle.announceMove(
              command.profileId(), sourceHouseholdId, command.destinationHouseholdId());
          endHomeAvailability(
              HomeAvailabilityEnd.builder()
                  .profileId(command.profileId())
                  .sourceHouseholdId(sourceHouseholdId)
                  .ending(new ShareAction.EndedByServer(identity.accountId()))
                  .now(now)
                  .build());
          // Invalidate pending share requests before creating the destination share to avoid a
          // uniqueness conflict.
          invalidateProfileBoundArtifacts(command.profileId(), PROFILE_TRANSFERRED, now);
          makeAvailableAtHome(command.profileId(), command.destinationHouseholdId(), now);
          audit(identity, "transferProfile", command.profileId(), command.reason());
          return profileRepository.findByIdAndReloadFromDatabase(command.profileId()).orElseThrow();
        },
        constraint ->
            switch (constraint) {
              case CHK_NAMES_UNIQUE -> Optional.of(new TransferRejections.NameConflict());
              case CHK_HOSTING_ADMIN -> Optional.of(new TransferRejections.NoEligibleAdmin());
              case CHK_ELIGIBLE_MANAGER ->
                  Optional.of(new TransferRejections.ReplacementManagerNotEligible());
              default -> Optional.empty();
            });
  }

  private void lockUnlinkedProfileForTransfer(UUID profileId) {
    if (!profileRepository.lockById(profileId)) {
      throw new MutationRejection(new TransferRejections.ProfileNotFound());
    }

    if (userAccountRepository.findByPersonalProfileId(profileId).isPresent()) {
      throw new MutationRejection(new TransferRejections.ProfileLinked());
    }
  }

  public Outcome<UUID, TransferRejections.AdministrativelyDeleteProfile>
      administrativelyDeleteProfile(AuthenticatedIdentity identity, UUID profileId, String reason) {
    if (isBlank(reason)) {
      return Outcome.rejected(new TransferRejections.ReasonRequired());
    }

    Optional<TransferRejections.AdministrativelyDeleteProfile> refusal =
        AuthorizationRefusal.from(
            authorizationService.decide(
                identity, new Intent.AdministrativelyDeleteProfile(profileId)),
            AuthorizationRefusal.Response
                .<TransferRejections.AdministrativelyDeleteProfile>hiddenUnless(
                    () -> mayViewProfile(identity, profileId),
                    TransferRejections.ProfileNotFound::new)
                .reauthenticatedAs(TransferRejections.ReauthenticationRequired::new));
    if (refusal.isPresent()) {
      return Outcome.rejected(refusal.get());
    }

    if (userAccountRepository.findByPersonalProfileId(profileId).isPresent()) {
      // A linked Profile is deleted only with its Account.
      return Outcome.rejected(new TransferRejections.ProfileLinked());
    }

    return mutationTransactions.write(
        () -> {
          // Locked before its shares are read, so none ends unseen before they are announced.
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new TransferRejections.ProfileNotFound());
          }

          var now = clock.instant();
          shareRepository
              .findByProfileIdAndStatus(profileId, ProfileShareStatus.ACTIVE)
              .forEach(share ->
                  authSessionRepository.clearProfileSelectionFromLiveSessions(
                      profileId, share.getHouseholdId()));
          invalidateProfileBoundArtifacts(profileId, PROFILE_DELETED, now);
          shareLifecycle.announceDeletionWithProfile(profileId, now);
          notificationDismissals.profileDeleted(profileId);
          events.publishEvent(new ProfileDeletionEvent(profileId));
          if (!profileRepository.tryDeleteUnlinked(profileId)) {
            throw profileDeletionRejection(profileId);
          }

          audit(identity, "administrativelyDeleteProfile", profileId, reason);
          return profileId;
        },
        _ -> Optional.empty());
  }

  private MutationRejection profileDeletionRejection(UUID profileId) {
    if (userAccountRepository.findByPersonalProfileId(profileId).isPresent()) {
      return new MutationRejection(new TransferRejections.ProfileLinked());
    }

    return new MutationRejection(new TransferRejections.ProfileNotFound());
  }

  private void endHomeAvailability(HomeAvailabilityEnd end) {
    shareRepository
        .findByProfileIdAndHouseholdIdAndStatus(
            end.profileId(), end.sourceHouseholdId(), ProfileShareStatus.ACTIVE)
        .ifPresent(share -> shareLifecycle.tryEndActive(share.getId(), end.ending(), end.now()));
    authSessionRepository.clearProfileSelectionFromLiveSessions(
        end.profileId(), end.sourceHouseholdId());
  }

  private void makeAvailableAtHome(UUID profileId, UUID destinationHouseholdId, Instant now) {
    var alreadyAvailable =
        shareRepository
            .findByProfileIdAndHouseholdIdAndStatus(
                profileId, destinationHouseholdId, ProfileShareStatus.ACTIVE)
            .isPresent();
    if (alreadyAvailable) {
      return;
    }

    shareLifecycle.create(
        ProfileHouseholdShare.builder()
            .profileId(profileId)
            .householdId(destinationHouseholdId)
            .status(ProfileShareStatus.ACTIVE)
            .decidedAt(now)
            .build(),
        now);
  }

  private void invalidateProfileBoundArtifacts(UUID profileId, String reason, Instant now) {
    accountInvitationRepository.invalidatePendingByProfileId(profileId, reason, now);
    managerInvitationLifecycle.invalidatePendingByProfileId(profileId, reason, now);
    // Read after any wait above, so a share request whose time ran out meanwhile is stored as
    // expired.
    shareLifecycle.invalidatePendingByProfileId(profileId, reason, clock.instant());
  }

  private Optional<TransferRejections.TransferProfile> localManagerRefusal(
      TransferProfileCommand command) {
    if (command.localManagerAccountId() == null) {
      return Optional.of(new TransferRejections.LocalManagerRequired());
    }

    var manager = userAccountRepository.findById(command.localManagerAccountId());
    if (manager.isEmpty()) {
      return Optional.of(new TransferRejections.LocalManagerNotFound());
    }

    var eligible =
        manager
            .filter(
                candidate -> candidate.getHouseholdId().equals(command.destinationHouseholdId()))
            .filter(this::isEligible)
            .isPresent();
    if (!eligible) {
      return Optional.of(new TransferRejections.ReplacementManagerNotEligible());
    }

    return Optional.empty();
  }

  private boolean isEligible(UserAccount account) {
    return profileRepository
        .findById(account.getPersonalProfileId())
        .filter(profile -> !profile.isRestricted())
        .isPresent();
  }

  // No decision is possible about a missing Profile. It reads as hidden, because "unavailable"
  // would tell the caller that no such Profile exists.
  private boolean mayViewProfile(AuthenticatedIdentity identity, UUID profileId) {
    return profileRepository.findById(profileId).isPresent()
        && authorizationService.isAllowed(
            identity, new Intent.ViewProfileAdministration(profileId));
  }

  private void audit(
      AuthenticatedIdentity identity, String operation, UUID profileId, String reason) {
    securityAuditEventRepository.append(
        SecurityAuditEntry.builder()
            .operation(operation)
            .actorAccountId(identity.accountId())
            .reason(reason)
            .resource("profileId", profileId)
            .build());
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  /** How a transferred Profile's share into the Household it leaves ends, and when. */
  @Builder
  private record HomeAvailabilityEnd(
      UUID profileId, UUID sourceHouseholdId, ShareAction.Ending ending, Instant now) {}

  @Builder
  public record TransferProfileCommand(
      UUID profileId, UUID destinationHouseholdId, UUID localManagerAccountId, String reason) {}
}
