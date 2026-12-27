package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfilePolicyTarget;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.language.ProfileLanguagePreferences;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.language.LanguagePreferenceRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerLifecycle;
import com.streamarr.server.services.auth.ProfilePinHasher;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfilePolicyTransition;
import com.streamarr.server.services.authorization.ProfileSafetyRule;
import com.streamarr.server.services.language.PreferredAudioLanguagesRule;
import com.streamarr.server.services.mutation.MutationRejection;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Profile administration (ADR 0024). Kind and ceiling changes are decided inside the write
 * transaction on the locked row; PIN hashing runs outside every transaction.
 */
@Service
@RequiredArgsConstructor
public class ProfileAdministrationService {

  private static final String CHK_NAMES_UNIQUE = "chk_household_profile_names_unique";
  private static final String CHK_HOSTING_ADMIN = "chk_hosting_household_retains_eligible_admin";
  private static final String CHK_ELIGIBLE_MANAGER = "chk_profile_home_anchor";
  private static final String CHK_RESTRICTED_AUTHORITY =
      "chk_restricted_account_holds_no_authority";

  private final AuthorizationService authorizationService;
  private final ProfileAuthorityExplanation authorityExplanation;
  private final ProfileRepository profileRepository;
  private final ProfileManagerLifecycle managerLifecycle;
  private final ProfileHouseholdShareRepository shareRepository;
  private final ProfileShareLifecycle shareLifecycle;
  private final NotificationDismissals notificationDismissals;
  private final HouseholdRepository householdRepository;
  private final UserAccountRepository userAccountRepository;
  private final AccountInvitationRepository accountInvitationRepository;
  private final ProfileManagerInvitationLifecycle managerInvitationLifecycle;
  private final ProfileManagerInvitationRepository managerInvitationRepository;
  private final LeavingManagerProposals leavingManagerProposals;
  private final SecurityAuditEventRepository securityAuditEventRepository;
  private final LanguagePreferenceRepository languagePreferenceRepository;
  private final ProfilePinHasher profilePinHasher;
  private final MutationTransactions mutationTransactions;
  private final Clock clock;

  public Outcome<Profile, ProfileRejections.CreateProfile> createProfile(
      AuthenticatedIdentity identity, CreateProfileCommand command) {
    var inputRejection = creationInputRejection(command);
    if (inputRejection.isPresent()) {
      return Outcome.rejected(inputRejection.get());
    }

    var intent = creationIntentFor(command);
    return mutationTransactions.write(
        () -> createProfileInsideTransaction(identity, command, intent),
        this::creationConstraintRejection);
  }

  private Intent.UnitIntent creationIntentFor(CreateProfileCommand command) {
    return command.localManagerAccountId() == null
        ? new Intent.CreateProfile(command.householdId())
        : new Intent.CreateProfileWithLocalManager(command.householdId());
  }

  private Profile createProfileInsideTransaction(
      AuthenticatedIdentity identity, CreateProfileCommand command, Intent.UnitIntent intent) {
    enforceProfileCreationAuthorization(identity, command, intent);
    requireHouseholdExists(command.householdId());
    requireEligibleLocalManager(command);

    var profile = persistProfile(command);
    grantProfileManagement(identity, command, profile);
    shareProfileWithHousehold(command, profile);
    return profile;
  }

  private Optional<ProfileRejections.CreateProfile> creationInputRejection(
      CreateProfileCommand command) {
    if (!NameRule.accepts(command.name())) {
      return Optional.of(new ProfileRejections.ProfileNameRequired());
    }

    if (isNegative(command.maximumAllowedRatingAge())) {
      return Optional.of(new ProfileRejections.MaximumAllowedRatingAgeInvalid());
    }

    return Optional.empty();
  }

  private void enforceProfileCreationAuthorization(
      AuthenticatedIdentity identity, CreateProfileCommand command, Intent.UnitIntent intent) {
    var refusal =
        refusalOf(
            identity,
            intent,
            AuthorizationRefusal.Response.hiddenUnless(
                () -> mayViewHousehold(identity, command.householdId()),
                ProfileRejections.HouseholdNotFound::new));
    if (refusal.isPresent()) {
      throw new MutationRejection(refusal.get());
    }
  }

  private void requireHouseholdExists(UUID householdId) {
    if (householdRepository.findById(householdId).isEmpty()) {
      throw new MutationRejection(new ProfileRejections.HouseholdNotFound());
    }
  }

  private void requireEligibleLocalManager(CreateProfileCommand command) {
    if (command.localManagerAccountId() == null) {
      return;
    }

    var localManager =
        userAccountRepository
            .findById(command.localManagerAccountId())
            .orElseThrow(
                () -> new MutationRejection(new ProfileRejections.ProfileManagerNotEligible()));
    if (!isEligibleLocalManager(localManager, command.householdId())) {
      throw new MutationRejection(new ProfileRejections.ManagerNotEligible());
    }
  }

  private Profile persistProfile(CreateProfileCommand command) {
    return profileRepository.saveAndFlush(
        Profile.builder()
            .householdId(command.householdId())
            .name(command.name().strip())
            .kind(command.kind() == null ? ProfileKind.ADULT : command.kind())
            .maximumAllowedRatingAge(command.maximumAllowedRatingAge())
            .build());
  }

  private void grantProfileManagement(
      AuthenticatedIdentity identity, CreateProfileCommand command, Profile profile) {
    managerLifecycle.tryGrantDirectManagement(identity.accountId(), profile.getId());
    if (command.localManagerAccountId() == null
        || command.localManagerAccountId().equals(identity.accountId())) {
      return;
    }

    managerLifecycle.tryGrantDirectManagement(command.localManagerAccountId(), profile.getId());
  }

  private void shareProfileWithHousehold(CreateProfileCommand command, Profile profile) {
    shareLifecycle.create(
        ProfileHouseholdShare.builder()
            .profileId(profile.getId())
            .householdId(command.householdId())
            .status(ProfileShareStatus.ACTIVE)
            .build(),
        clock.instant());
  }

  private Optional<ProfileRejections.CreateProfile> creationConstraintRejection(String constraint) {
    return switch (constraint) {
      case CHK_NAMES_UNIQUE -> Optional.of(new ProfileRejections.ProfileNameTaken());
      case CHK_ELIGIBLE_MANAGER -> Optional.of(new ProfileRejections.EligibleManagerRequired());
      case CHK_RESTRICTED_AUTHORITY -> Optional.of(new ProfileRejections.ManagerNotEligible());
      default -> Optional.empty();
    };
  }

  public Outcome<Profile, ProfileRejections.RenameProfile> renameProfile(
      AuthenticatedIdentity identity, UUID profileId, String name) {
    if (!NameRule.accepts(name)) {
      return Outcome.rejected(new ProfileRejections.ProfileNameRequired());
    }

    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var refusal = editRefusal(identity, new Intent.RenameProfile(profileId), profileId);
          if (refusal.isPresent()) {
            throw new MutationRejection(refusal.get());
          }

          if (!profileRepository.tryRename(profileId, name.strip())) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          return profileRepository.findByIdAndReloadFromDatabase(profileId).orElseThrow();
        },
        constraint ->
            CHK_NAMES_UNIQUE.equals(constraint)
                ? Optional.of(new ProfileRejections.ProfileNameTaken())
                : Optional.empty());
  }

  public Outcome<Profile, ProfileRejections.SetProfilePicture> setProfilePicture(
      AuthenticatedIdentity identity, UUID profileId, String picture) {
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var refusal = editRefusal(identity, new Intent.SetProfilePicture(profileId), profileId);
          if (refusal.isPresent()) {
            throw new MutationRejection(refusal.get());
          }

          if (!profileRepository.trySetPicture(profileId, picture)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          return profileRepository.findByIdAndReloadFromDatabase(profileId).orElseThrow();
        },
        _ -> Optional.empty());
  }

  public Outcome<Profile, ProfileRejections.ChangeProfilePolicy> changeProfileKind(
      AuthenticatedIdentity identity, UUID profileId, ProfileKind kind) {
    return applyPolicyChange(identity, new Intent.ChangeProfileKind(profileId, kind), profileId);
  }

  public Outcome<Profile, ProfileRejections.ChangeProfilePolicy> setProfileContentCeiling(
      AuthenticatedIdentity identity, UUID profileId, int maximumAllowedRatingAge) {
    if (maximumAllowedRatingAge < 0) {
      return Outcome.rejected(new ProfileRejections.MaximumAllowedRatingAgeInvalid());
    }

    return applyPolicyChange(
        identity,
        new Intent.SetProfileContentCeiling(profileId, maximumAllowedRatingAge),
        profileId);
  }

  public Outcome<Profile, ProfileRejections.ChangeProfilePolicy> removeProfileContentCeiling(
      AuthenticatedIdentity identity, UUID profileId) {
    return applyPolicyChange(
        identity, new Intent.RemoveProfileContentCeiling(profileId), profileId);
  }

  public Outcome<Profile, ProfileRejections.SetProfilePin> setProfilePin(
      AuthenticatedIdentity identity, UUID profileId, String pin) {
    if (profileRepository.findById(profileId).isEmpty()) {
      return Outcome.rejected(new ProfileRejections.ProfileNotFound());
    }

    var refusal = editRefusal(identity, new Intent.ManageProfilePin(profileId), profileId);
    if (refusal.isPresent()) {
      return Outcome.rejected(refusal.get());
    }

    if (!profilePinHasher.isWellFormed(pin)) {
      return Outcome.rejected(new ProfileRejections.PinMalformed());
    }

    var pinHash = profilePinHasher.hash(pin);
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var authoritativeRefusal =
              editRefusal(identity, new Intent.ManageProfilePin(profileId), profileId);
          if (authoritativeRefusal.isPresent()) {
            throw new MutationRejection(authoritativeRefusal.get());
          }

          if (!profileRepository.trySetPinHash(profileId, pinHash)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          return profileRepository.findByIdAndReloadFromDatabase(profileId).orElseThrow();
        },
        _ -> Optional.empty());
  }

  public Outcome<Profile, ProfileRejections.RemoveProfilePin> removeProfilePin(
      AuthenticatedIdentity identity, UUID profileId) {
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var refusal = editRefusal(identity, new Intent.ManageProfilePin(profileId), profileId);
          if (refusal.isPresent()) {
            throw new MutationRejection(refusal.get());
          }

          var wouldLockIn = wouldLockIn(identity, profileId);
          if (wouldLockIn.isPresent()) {
            throw new MutationRejection(wouldLockIn.get());
          }

          if (!profileRepository.trySetPinHash(profileId, null)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          return profileRepository.findByIdAndReloadFromDatabase(profileId).orElseThrow();
        },
        _ -> Optional.empty());
  }

  public Outcome<Profile, ProfileRejections.AdministrativelyResetProfilePin>
      administrativelyResetProfilePin(
          AuthenticatedIdentity identity, UUID profileId, String pin, String reason) {
    if (isBlank(reason)) {
      return Outcome.rejected(new ProfileRejections.ReasonRequired());
    }

    if (profileRepository.findById(profileId).isEmpty()) {
      return Outcome.rejected(new ProfileRejections.ProfileNotFound());
    }

    var refusal = resetRefusal(identity, profileId);
    if (refusal.isPresent()) {
      return Outcome.rejected(refusal.get());
    }

    if (!profilePinHasher.isWellFormed(pin)) {
      return Outcome.rejected(new ProfileRejections.PinMalformed());
    }

    var pinHash = profilePinHasher.hash(pin);
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var authoritativeRefusal = resetRefusal(identity, profileId);
          if (authoritativeRefusal.isPresent()) {
            throw new MutationRejection(authoritativeRefusal.get());
          }

          if (!profileRepository.trySetPinHash(profileId, pinHash)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          securityAuditEventRepository.append(
              SecurityAuditEntry.builder()
                  .operation("administrativelyResetProfilePin")
                  .actorAccountId(identity.accountId())
                  .reason(reason)
                  .resource("profileId", profileId)
                  .build());
          return profileRepository.findByIdAndReloadFromDatabase(profileId).orElseThrow();
        },
        _ -> Optional.empty());
  }

  /**
   * Replaces the Profile's own language preferences for one of its managers, whether or not its
   * session has the Profile selected (ADR 0024 §ProfileManager). Only a caller that may make the
   * change learns what is wrong with the audio languages.
   */
  public Outcome<ProfileLanguagePreferences, ProfileRejections.SetProfileLanguagePreferences>
      setProfileLanguagePreferences(
          AuthenticatedIdentity identity, UUID profileId, ProfileLanguagePreferences preferences) {
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var refusal =
              editRefusal(identity, new Intent.SetProfileLanguagePreferences(profileId), profileId);
          if (refusal.isPresent()) {
            throw new MutationRejection(refusal.get());
          }

          var refused = PreferredAudioLanguagesRule.rejectionOf(preferences.audioLanguages());
          if (refused.isPresent()) {
            throw new MutationRejection(
                new ProfileRejections.PreferredAudioLanguagesRefused(refused.get()));
          }

          if (!languagePreferenceRepository.trySetProfilePreferences(profileId, preferences)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          return preferences;
        },
        _ -> Optional.empty());
  }

  public Outcome<UUID, ProfileRejections.DeleteProfile> deleteProfile(
      AuthenticatedIdentity identity, UUID profileId) {
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          var refusal =
              refusalOf(
                  identity,
                  new Intent.DeleteProfile(profileId),
                  AuthorizationRefusal.Response.<ProfileRejections.DeleteProfile>hiddenUnless(
                          () -> mayViewProfile(identity, profileId),
                          ProfileRejections.ProfileNotFound::new)
                      .visibleAs(() -> Optional.of(deletionRefusal(identity, profileId)))
                      .reauthenticatedAs(ProfileRejections.ReauthenticationRequired::new));
          if (refusal.isPresent()) {
            throw new MutationRejection(refusal.get());
          }

          // An invitation that still waits to the Profile's managers blocks, even one invalidated
          // for its Account, so deletion never tells them what became of that Account (ADR 0024).
          if (managerInvitationRepository.existsWaitingForProfile(profileId, clock.instant())) {
            throw new MutationRejection(new ProfileRejections.ProfileNotDeletable());
          }

          profileRepository.lockProfileDeletionAcrossHouseholds(profileId);
          accountInvitationRepository.invalidatePendingByProfileId(
              profileId, "Profile deleted", clock.instant());
          managerInvitationLifecycle.invalidatePendingByProfileId(
              profileId, "Profile deleted", clock.instant());
          shareLifecycle.announceDeletionWithProfile(profileId, clock.instant());
          notificationDismissals.profileDeleted(profileId);
          profileRepository.deleteById(profileId);
          profileRepository.flush();
          securityAuditEventRepository.append(
              SecurityAuditEntry.builder()
                  .operation("deleteProfile")
                  .actorAccountId(identity.accountId())
                  .resource("profileId", profileId)
                  .build());
          return profileId;
        },
        _ -> Optional.empty());
  }

  private Outcome<Profile, ProfileRejections.ChangeProfilePolicy> applyPolicyChange(
      AuthenticatedIdentity identity, Intent.ProfilePolicyChange intent, UUID profileId) {
    return mutationTransactions.write(
        () -> {
          if (!profileRepository.lockById(profileId)) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          // Decided inside the transaction: the planner locks the row, so the classified state
          // holds until commit and the write below applies exactly the normalized target.
          var transition = decideTransition(identity, intent, profileId);
          if (!profileRepository.tryApplyPolicy(
              profileId,
              new ProfilePolicyTarget(transition.targetKind(), transition.targetCeiling()))) {
            throw new MutationRejection(new ProfileRejections.ProfileNotFound());
          }

          invalidateProposalsWhenRestricted(profileId, transition);
          announceOwnAccountWhenItsManagementChanged(profileId, transition);

          // The decision above JPA-loaded this row in this transaction; re-read past the
          // first-level cache or the payload, and the decisions about the Profile's share requests,
          // would show the pre-transition state.
          var changed = profileRepository.findByIdAndReloadFromDatabase(profileId).orElseThrow();
          withdrawShareRequestsWhenSelfManaged(changed);
          return changed;
        },
        constraint ->
            switch (constraint) {
              case CHK_ELIGIBLE_MANAGER ->
                  Optional.of(new ProfileRejections.EligibleManagerRequired());
              case CHK_RESTRICTED_AUTHORITY ->
                  Optional.of(new ProfileRejections.RestrictedAccountAuthority());
              case CHK_HOSTING_ADMIN ->
                  Optional.of(new ProfileRejections.HostingHouseholdLacksEligibleAdmin());
              default -> Optional.empty();
            });
  }

  /**
   * Restricting a linked Personal Profile ends the person's eligibility to manage Profiles (ADR
   * 0024), so a pending invitation naming them must not later restore it. They no longer manage
   * that Profile either, so the invitations and the share requests that they sent for it end too.
   */
  private void invalidateProposalsWhenRestricted(
      UUID profileId, ProfilePolicyTransition transition) {
    var restricted =
        transition.targetKind() == ProfileKind.KID || transition.targetCeiling() != null;
    if (!restricted) {
      return;
    }

    userAccountRepository
        .findByPersonalProfileId(profileId)
        .ifPresent(linked -> withdrawProposalsOf(linked.getId(), profileId));
  }

  /** The Account whose own Profile it is manages it exactly while it is unrestricted (ADR 0024). */
  private void announceOwnAccountWhenItsManagementChanged(
      UUID profileId, ProfilePolicyTransition transition) {
    switch (transition.classification()) {
      case LIFT_FINAL_RESTRICTION, RESTRICT_SOVEREIGN_ADULT ->
          userAccountRepository
              .findByPersonalProfileId(profileId)
              .ifPresent(linked -> managerLifecycle.announceOwnAccount(linked.getId(), profileId));
      case ORDINARY_EDIT, KIND_CHANGE -> {
        // Whether its own Account manages the Profile stays the same.
      }
    }
  }

  private void withdrawProposalsOf(UUID restrictedAccountId, UUID personalProfileId) {
    managerInvitationLifecycle.invalidatePendingForItsAccount(
        restrictedAccountId, "recipient became ineligible", clock.instant());
    // Read after any wait above, so what ran out meanwhile is stored as expired.
    leavingManagerProposals.withdraw(personalProfileId, restrictedAccountId, clock.instant());
  }

  /**
   * An unrestricted Personal Profile is self-managed, and only its own Account or a ServerAdmin
   * sends a share request for it (ADR 0024). One that a manager sent while the Profile was
   * restricted could no longer be accepted, so it stops waiting.
   */
  private void withdrawShareRequestsWhenSelfManaged(Profile profile) {
    if (profile.isRestricted()) {
      return;
    }

    // Every sender is checked before the first share request is withdrawn, because a check locks
    // Accounts, which come before shares in the lock order.
    var withdrawn =
        shareRepository
            .findByProfileIdAndStatus(profile.getId(), ProfileShareStatus.PENDING)
            .stream()
            .filter(shareRequest -> !requesterMayStillSend(shareRequest))
            .toList();

    // A check can wait for an Account. A share request whose time ran out meanwhile has expired,
    // and nobody withdrew it, so the clock is read again for each one.
    withdrawn.forEach(shareRequest ->
        shareLifecycle.tryInvalidatePending(
            shareRequest.getId(),
            ProfileShareLifecycle.REQUESTER_NO_LONGER_AUTHORIZED,
            clock.instant()));
  }

  private boolean requesterMayStillSend(ProfileHouseholdShare shareRequest) {
    var requesterId = shareRequest.getRequestedByAccountId();
    return requesterId != null
        && AuthorizationService.allows(
            authorizationService.decideForAccount(
                requesterId, new Intent.RequestProfileShare(shareRequest.getProfileId())));
  }

  private ProfilePolicyTransition decideTransition(
      AuthenticatedIdentity identity, Intent.ProfilePolicyChange intent, UUID profileId) {
    return switch (authorizationService.decide(identity, intent)) {
      case Decision.Allowed<ProfilePolicyTransition>(var transition) -> transition;
      case Decision.Failed<ProfilePolicyTransition> _ ->
          throw new AuthorizationUnavailableException();
      case Decision.Denied<ProfilePolicyTransition>(var reason) ->
          throw new MutationRejection(
              AuthorizationRefusal.of(
                  reason,
                  AuthorizationRefusal.Response.<ProfileRejections.ChangeProfilePolicy>hiddenUnless(
                          () -> mayViewProfile(identity, profileId),
                          ProfileRejections.ProfileNotFound::new)
                      .visibleAs(() -> authorityExplanation.managersOnly(identity, profileId))
                      .reauthenticatedAs(ProfileRejections.ReauthenticationRequired::new)));
    };
  }

  /**
   * The shared error contract for ordinary edits: not-found when the caller may not read the
   * Profile; when it may, why only the Profile's managers may make the change, or FORBIDDEN.
   */
  private Optional<ProfileRejections.EditRefusal> editRefusal(
      AuthenticatedIdentity identity, Intent.UnitIntent intent, UUID profileId) {
    return refusalOf(
        identity,
        intent,
        AuthorizationRefusal.Response.<ProfileRejections.EditRefusal>hiddenUnless(
                () -> mayViewProfile(identity, profileId), ProfileRejections.ProfileNotFound::new)
            .visibleAs(() -> authorityExplanation.managersOnly(identity, profileId)));
  }

  // A caller that may read the Profile learns why it may not delete it: only its managers may, or
  // what deletion needs.
  private ProfileRejections.DeleteProfile deletionRefusal(
      AuthenticatedIdentity identity, UUID profileId) {
    return authorityExplanation
        .managersOnly(identity, profileId)
        .map(ProfileRejections.DeleteProfile.class::cast)
        .orElseGet(ProfileRejections.ProfileNotDeletable::new);
  }

  private Optional<ProfileRejections.AdministrativelyResetProfilePin> resetRefusal(
      AuthenticatedIdentity identity, UUID profileId) {
    return refusalOf(
        identity,
        new Intent.AdministrativelyResetProfilePin(profileId),
        AuthorizationRefusal.Response
            .<ProfileRejections.AdministrativelyResetProfilePin>hiddenUnless(
                () -> mayViewProfile(identity, profileId), ProfileRejections.ProfileNotFound::new)
            .reauthenticatedAs(ProfileRejections.ReauthenticationRequired::new));
  }

  private <R> Optional<R> refusalOf(
      AuthenticatedIdentity identity,
      Intent.UnitIntent intent,
      AuthorizationRefusal.Response<R> response) {
    return AuthorizationRefusal.from(authorizationService.decide(identity, intent), response);
  }

  /**
   * Refuses removal when it would lock the Profile in any Household where it is available. The
   * Household is named only for a caller who may already see that the Profile is available there.
   */
  private Optional<ProfileRejections.WouldLockProfile> wouldLockIn(
      AuthenticatedIdentity identity, UUID profileId) {
    var activeShares =
        shareRepository.findByProfileIdAndStatus(profileId, ProfileShareStatus.ACTIVE);
    for (var share : activeShares) {
      var householdId = share.getHouseholdId();
      var available = profileRepository.findAvailableInHousehold(householdId);
      var requiring = ProfileSafetyRule.profilesRequiringPin(available);
      if (requiring.contains(profileId)) {
        var household =
            seesTheProfileIn(identity, profileId, householdId)
                ? householdRepository.findById(householdId)
                : Optional.<Household>empty();
        return Optional.of(new ProfileRejections.WouldLockProfile(household));
      }
    }

    return Optional.empty();
  }

  private boolean mayViewProfile(AuthenticatedIdentity identity, UUID profileId) {
    return authorizationService.isAllowed(
        identity, new Intent.ViewProfileAdministration(profileId));
  }

  // Whoever may use the Household, manages the Profile or is a ServerAdmin may already see that the
  // Profile is available there (ADR 0024 §PIN safety); viewProfileManagers allows the last two.
  private boolean seesTheProfileIn(
      AuthenticatedIdentity identity, UUID profileId, UUID householdId) {
    return userAccountRepository.mayUseHousehold(identity.accountId(), householdId)
        || authorizationService.isAllowed(identity, new Intent.ViewProfileManagers(profileId));
  }

  private boolean mayViewHousehold(AuthenticatedIdentity identity, UUID householdId) {
    return authorizationService.isAllowed(
        identity, new Intent.ViewHouseholdAdministration(householdId));
  }

  private boolean isEligibleLocalManager(UserAccount account, UUID householdId) {
    if (!account.getHouseholdId().equals(householdId)
        || account.getHouseholdRole() != HouseholdRole.ADMIN) {
      return false;
    }

    return profileRepository
        .findById(account.getPersonalProfileId())
        .filter(profile -> profile.getKind() == ProfileKind.ADULT)
        .filter(profile -> !profile.isRestricted())
        .isPresent();
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean isNegative(Integer value) {
    return value != null && value < 0;
  }

  @Builder
  public record CreateProfileCommand(
      UUID householdId,
      String name,
      ProfileKind kind,
      Integer maximumAllowedRatingAge,
      UUID localManagerAccountId) {}
}
