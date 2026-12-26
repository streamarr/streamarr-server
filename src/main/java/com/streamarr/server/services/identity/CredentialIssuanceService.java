package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.AccountInvitation;
import com.streamarr.server.domain.auth.AccountInvitationMode;
import com.streamarr.server.domain.auth.AccountInvitationShareHousehold;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.PasswordResetCode;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManagerEligibility;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.properties.CredentialCodeProperties;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.AccountInvitationShareHouseholdRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.EmailAddressValidator;
import com.streamarr.server.services.auth.InvitationLifetime;
import com.streamarr.server.services.auth.OpaqueOneTimeCodes;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.mutation.MutationRejection;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * Issues and cancels opaque one-time credentials (ADR 0024 §Invitations, §Account). The raw code
 * exists only in the returned value; replacement atomically invalidates the older pending one.
 */
@Service
@RequiredArgsConstructor
public class CredentialIssuanceService {

  private final AuthorizationService authorizationService;
  private final AccountInvitationRepository invitationRepository;
  private final PasswordResetCodeRepository resetCodeRepository;
  private final UserAccountRepository userAccountRepository;
  private final HouseholdRepository householdRepository;
  private final ProfileRepository profileRepository;
  private final ProfileHouseholdShareRepository shareRepository;
  private final AccountInvitationShareHouseholdRepository shareHouseholdRepository;
  private final SecurityAuditEventRepository securityAuditEventRepository;
  private final OpaqueOneTimeCodes opaqueCodes;
  private final CredentialCodeProperties properties;
  private final InvitationLifetime invitationLifetime;
  private final MutationTransactions mutationTransactions;
  private final Clock clock;

  public Outcome<IssuedInvitation, CredentialRejections.Issue> issueAccountInvitation(
      AuthenticatedIdentity identity, IssueInvitationCommand command) {
    authorizationService.requireAllowed(identity, new Intent.IssueAccountInvitation());
    return issueAuthorizedAccountInvitation(identity, command);
  }

  private Outcome<IssuedInvitation, CredentialRejections.Issue> issueAuthorizedAccountInvitation(
      AuthenticatedIdentity identity, IssueInvitationCommand command) {
    return switch (EmailAddressValidator.validate(command.recipientEmail())) {
      case EmailAddressValidator.Blank _ ->
          Outcome.rejected(new CredentialRejections.EmailRequired());
      case EmailAddressValidator.Malformed _ ->
          Outcome.rejected(new CredentialRejections.EmailInvalid());
      case EmailAddressValidator.Valid(var recipientEmail) ->
          issueInvitationTo(identity, command.toBuilder().recipientEmail(recipientEmail).build());
    };
  }

  public Outcome<IssuedInvitation, CredentialRejections.Issue> issueAccountInvitationWithNewProfile(
      AuthenticatedIdentity identity, IssueInvitationWithNewProfileCommand command) {
    return issueAccountInvitation(
        identity,
        IssueInvitationCommand.builder()
            .recipientEmail(command.recipientEmail())
            .householdId(command.householdId())
            .householdRole(command.householdRole())
            .mode(AccountInvitationMode.CREATE)
            .profileName(command.profileName())
            .profileKind(command.profileKind())
            .maximumAllowedRatingAge(command.maximumAllowedRatingAge())
            .localManagerAccountId(command.localManagerAccountId())
            .build());
  }

  public Outcome<IssuedInvitation, CredentialRejections.Issue> issueAccountInvitationForProfile(
      AuthenticatedIdentity identity, IssueInvitationForProfileCommand command) {
    authorizationService.requireAllowed(identity, new Intent.IssueAccountInvitation());
    if (command.profileId() == null) {
      return Outcome.rejected(new CredentialRejections.LinkProfileRequired());
    }

    var profile = profileRepository.findById(command.profileId());
    if (profile.isEmpty()) {
      return Outcome.rejected(new CredentialRejections.LinkProfileNotFound());
    }

    return issueAuthorizedAccountInvitation(
        identity,
        IssueInvitationCommand.builder()
            .recipientEmail(command.recipientEmail())
            .householdId(profile.get().getHouseholdId())
            .householdRole(command.householdRole())
            .mode(AccountInvitationMode.LINK)
            .profileId(command.profileId())
            .householdIdsToRequestAgain(command.householdIdsToRequestAgain())
            .build());
  }

  public Optional<AccountInvitationProfilePreview> accountInvitationProfilePreview(
      AuthenticatedIdentity identity, UUID profileId) {
    authorizationService.requireAllowed(identity, new Intent.IssueAccountInvitation());
    var profile = profileRepository.findById(profileId);
    if (profile.isEmpty()) {
      return Optional.empty();
    }

    if (userAccountRepository.findByPersonalProfileId(profileId).isPresent()) {
      return Optional.empty();
    }

    var household = householdRepository.findById(profile.get().getHouseholdId());
    if (household.isEmpty()) {
      return Optional.empty();
    }

    var affectedHouseholdIds =
        shareRepository.findByProfileIdAndStatus(profileId, ProfileShareStatus.ACTIVE).stream()
            .map(share -> share.getHouseholdId())
            .filter(id -> !id.equals(profile.get().getHouseholdId()))
            .distinct()
            .toList();
    var affectedHouseholds =
        householdRepository.findAllById(affectedHouseholdIds).stream()
            .map(affected -> new AffectedHousehold(affected.getId(), affected.getName()))
            .sorted(
                Comparator.comparing(
                        AffectedHousehold::householdName, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(AffectedHousehold::householdId))
            .toList();
    return Optional.of(
        new AccountInvitationProfilePreview(
            profile.get().getId(),
            profile.get().getName(),
            household.get().getId(),
            household.get().getName(),
            affectedHouseholds));
  }

  /** The remaining refusals and the write, for a command whose recipient email is normalized. */
  private Outcome<IssuedInvitation, CredentialRejections.Issue> issueInvitationTo(
      AuthenticatedIdentity identity, IssueInvitationCommand command) {
    var mode = modeFor(command);
    var inputRejection = inputRejection(command, mode);
    if (inputRejection.isPresent()) {
      return Outcome.rejected(inputRejection.get());
    }

    var household = householdRepository.findById(command.householdId());
    if (household.isEmpty()) {
      return Outcome.rejected(new CredentialRejections.HouseholdNotFound());
    }

    var linkRejection = linkRejection(mode, command);
    if (linkRejection.isPresent()) {
      return Outcome.rejected(linkRejection.get());
    }

    var profile =
        mode == AccountInvitationMode.CREATE
            ? Optional.<Profile>empty()
            : profileRepository.findById(command.profileId());
    if (mode == AccountInvitationMode.LINK && profile.isEmpty()) {
      return Outcome.rejected(new CredentialRejections.LinkProfileNotFound());
    }

    var linkedProfile = profile.orElse(null);
    var shapeRejection = profileShapeRejection(command, mode, linkedProfile);
    if (shapeRejection.isPresent()) {
      return Outcome.rejected(shapeRejection.get());
    }

    var householdsToRequestAgainRejection =
        linkedProfile == null
            ? Optional.<CredentialRejections.Issue>empty()
            : householdsToRequestAgainRejection(linkedProfile, command);
    if (householdsToRequestAgainRejection.isPresent()) {
      return Outcome.rejected(householdsToRequestAgainRejection.get());
    }

    return issueInvitation(identity, command, household.get());
  }

  /**
   * Field-level refusals that need no Household: a blank name, an invalid ceiling, a used email.
   */
  private Optional<CredentialRejections.Issue> inputRejection(
      IssueInvitationCommand command, AccountInvitationMode mode) {
    if (mode == AccountInvitationMode.CREATE && !NameRule.accepts(command.profileName())) {
      return Optional.of(new CredentialRejections.ProfileNameRequired());
    }

    if (command.maximumAllowedRatingAge() != null && command.maximumAllowedRatingAge() < 0) {
      return Optional.of(new CredentialRejections.MaximumAllowedRatingAgeInvalid());
    }

    if (userAccountRepository.findByEmailIgnoreCase(command.recipientEmail()).isPresent()) {
      // An existing email cannot be invited or reassigned; ServerAdmin transfers instead.
      return Optional.of(new CredentialRejections.EmailAlreadyUsed());
    }

    return Optional.empty();
  }

  /**
   * Validates the new Profile against its Household's requirements: name, restriction, and required
   * manager.
   */
  private Optional<CredentialRejections.Issue> profileShapeRejection(
      IssueInvitationCommand command, AccountInvitationMode mode, Profile profile) {
    if (mode == AccountInvitationMode.CREATE
        && profileRepository.existsAvailableInHouseholdWithNameIgnoreCase(
            command.householdId(), command.profileName().strip())) {
      return Optional.of(new CredentialRejections.ProfileNameTaken());
    }

    var restricted = profile == null ? command.restricted() : profile.isRestricted();
    var emptyHousehold = userAccountRepository.findByHouseholdId(command.householdId()).isEmpty();
    if (restricted && emptyHousehold) {
      // The first Account becomes HouseholdAdmin, and a restricted Account holds no authority.
      return Optional.of(new CredentialRejections.RestrictedFirstAccount());
    }

    if (restricted && command.householdRole() == HouseholdRole.ADMIN) {
      // Otherwise acceptance would fail at commit (chk_restricted_account_holds_no_authority).
      return Optional.of(new CredentialRejections.RestrictedHouseholdAdmin());
    }

    if (mode == AccountInvitationMode.CREATE
        && restricted
        && command.localManagerAccountId() == null) {
      return Optional.of(new CredentialRejections.LocalManagerRequired());
    }

    if (command.localManagerAccountId() != null
        && !userAccountRepository.isEligibleProfileManager(
            command.localManagerAccountId(),
            command.householdId(),
            ProfileManagerEligibility.forRestricted(restricted))) {
      return Optional.of(new CredentialRejections.ProfileManagerNotEligible());
    }

    return Optional.empty();
  }

  private Outcome<IssuedInvitation, CredentialRejections.Issue> issueInvitation(
      AuthenticatedIdentity identity, IssueInvitationCommand command, Household household) {
    var recipientEmail = command.recipientEmail();
    var mode = modeFor(command);
    var issued = opaqueCodes.issue();
    return mutationTransactions.write(
        () -> {
          invitationRepository.lockInvitationIssuanceForRecipientEmail(recipientEmail);
          lockLinkProfile(command);
          requireIssuerStillAllowed(identity);
          var profile = requireLinkableProfile(mode, command);
          if (userAccountRepository.findByEmailIgnoreCase(recipientEmail).isPresent()) {
            throw new MutationRejection(new CredentialRejections.EmailAlreadyUsed());
          }

          var profileName = profile == null ? command.profileName().strip() : profile.getName();
          var profileKind =
              profile == null
                  ? Objects.requireNonNullElse(command.profileKind(), ProfileKind.ADULT)
                  : profile.getKind();
          var now = clock.instant();
          invitationRepository.expirePendingInvitationsForRecipientEmail(recipientEmail, now);
          invitationRepository.invalidatePendingInvitationsForRecipientEmail(
              recipientEmail, "replaced by a newer invitation", now);
          var invitation =
              invitationRepository.saveAndFlush(
                  AccountInvitation.builder()
                      .recipientEmail(recipientEmail)
                      .householdId(command.householdId())
                      .householdName(household.getName())
                      .householdRole(invitedRole(profile, command.householdRole()))
                      .mode(mode)
                      .profileId(profile == null ? null : profile.getId())
                      .profileName(profileName)
                      .profileKind(profileKind)
                      .maximumAllowedRatingAge(
                          profile == null
                              ? command.maximumAllowedRatingAge()
                              : profile.getMaximumAllowedRatingAge())
                      .localManagerAccountId(command.localManagerAccountId())
                      .issuerAccountId(identity.accountId())
                      .expiresAt(now.plus(invitationLifetime.invitationLifetime()))
                      .publicId(issued.publicId())
                      .secretDigest(issued.digest())
                      .build());
          saveHouseholdsToRequestAgain(invitation, command);
          return new IssuedInvitation(invitation, issued.code());
        },
        _ -> Optional.empty());
  }

  private void lockLinkProfile(IssueInvitationCommand command) {
    if (command.profileId() != null) {
      profileRepository.lockById(command.profileId());
    }
  }

  private Profile requireLinkableProfile(
      AccountInvitationMode mode, IssueInvitationCommand command) {
    if (mode == AccountInvitationMode.CREATE) {
      return null;
    }

    var rejection = linkRejection(mode, command);
    if (rejection.isPresent()) {
      throw new MutationRejection(rejection.get());
    }

    var profile = profileRepository.findById(command.profileId()).orElseThrow();
    var householdsToRequestAgainRejection = householdsToRequestAgainRejection(profile, command);
    if (householdsToRequestAgainRejection.isPresent()) {
      throw new MutationRejection(householdsToRequestAgainRejection.get());
    }

    return profile;
  }

  private static HouseholdRole invitedRole(Profile profile, HouseholdRole requestedRole) {
    if (profile != null && profile.isRestricted()) {
      return HouseholdRole.MEMBER;
    }

    return requestedRole;
  }

  /** CREATE has no Profile yet; LINK names an existing, unlinked one in that Household. */
  private Optional<CredentialRejections.Issue> linkRejection(
      AccountInvitationMode mode, IssueInvitationCommand command) {
    if (mode == AccountInvitationMode.CREATE) {
      return Optional.empty();
    }

    if (command.profileId() == null) {
      return Optional.of(new CredentialRejections.LinkProfileRequired());
    }

    var profile = profileRepository.findById(command.profileId());
    if (profile.isEmpty()) {
      return Optional.of(new CredentialRejections.LinkProfileNotFound());
    }

    if (userAccountRepository.findByPersonalProfileId(command.profileId()).isPresent()) {
      return Optional.of(new CredentialRejections.ProfileAlreadyLinked());
    }

    if (!profile.get().getHouseholdId().equals(command.householdId())) {
      return Optional.of(new CredentialRejections.ProfileNotInHousehold());
    }

    return Optional.empty();
  }

  /** Every Household to request again must exist and have an active share of the Profile now. */
  private Optional<CredentialRejections.Issue> householdsToRequestAgainRejection(
      Profile profile, IssueInvitationCommand command) {
    for (var householdId : householdIdsToRequestAgain(command)) {
      if (householdRepository.findById(householdId).isEmpty()) {
        return Optional.of(new CredentialRejections.HouseholdToRequestAgainNotFound());
      }

      var visiting =
          !householdId.equals(command.householdId())
              && shareRepository
                  .findByProfileIdAndHouseholdIdAndStatus(
                      profile.getId(), householdId, ProfileShareStatus.ACTIVE)
                  .isPresent();
      if (!visiting) {
        return Optional.of(new CredentialRejections.HouseholdToRequestAgainNotShared());
      }
    }

    return Optional.empty();
  }

  private void saveHouseholdsToRequestAgain(
      AccountInvitation invitation, IssueInvitationCommand command) {
    for (var householdId : householdIdsToRequestAgain(command)) {
      var name = householdRepository.findById(householdId).orElseThrow().getName();
      shareHouseholdRepository.saveAndFlush(
          AccountInvitationShareHousehold.builder()
              .invitationId(invitation.getId())
              .householdId(householdId)
              .householdName(name)
              .build());
    }
  }

  private static List<UUID> householdIdsToRequestAgain(IssueInvitationCommand command) {
    if (command.mode() != AccountInvitationMode.LINK
        || command.householdIdsToRequestAgain() == null) {
      return List.of();
    }

    return command.householdIdsToRequestAgain().stream().distinct().toList();
  }

  private static AccountInvitationMode modeFor(IssueInvitationCommand command) {
    return Objects.requireNonNullElse(command.mode(), AccountInvitationMode.CREATE);
  }

  public Outcome<AccountInvitation, CredentialRejections.Cancel> cancelAccountInvitation(
      AuthenticatedIdentity identity, UUID invitationId) {
    authorizationService.requireAllowed(identity, new Intent.CancelAccountInvitation());
    return mutationTransactions.write(
        () ->
            invitationRepository
                .cancelIfPendingAndUnexpired(invitationId, clock.instant())
                .orElseThrow(
                    () -> new MutationRejection(new CredentialRejections.InvitationNotPending())),
        _ -> Optional.empty());
  }

  public Outcome<IssuedResetCode, CredentialRejections.IssueReset> issuePasswordReset(
      AuthenticatedIdentity identity, UUID accountId, String reason) {
    if (isBlank(reason)) {
      return Outcome.rejected(new CredentialRejections.ReasonRequired());
    }

    var refusal = resetRefusal(identity, accountId);
    if (refusal.isPresent()) {
      return Outcome.rejected(refusal.get());
    }

    if (userAccountRepository.findById(accountId).isEmpty()) {
      return Outcome.rejected(new CredentialRejections.AccountNotFound());
    }

    var issued = opaqueCodes.issue();
    return mutationTransactions.write(
        () -> {
          lockResetParticipants(identity, accountId);
          requireIssuerStillAllowed(identity);
          var now = clock.instant();
          resetCodeRepository.expirePendingPasswordResetCodesForAccount(accountId, now);
          resetCodeRepository.invalidatePendingPasswordResetCodesForAccount(
              accountId, "replaced by a newer code", now);
          var code =
              resetCodeRepository.saveAndFlush(
                  PasswordResetCode.builder()
                      .accountId(accountId)
                      .issuerAccountId(identity.accountId())
                      .expiresAt(now.plus(properties.passwordResetTtl()))
                      .publicId(issued.publicId())
                      .secretDigest(issued.digest())
                      .build());
          securityAuditEventRepository.append(
              SecurityAuditEntry.builder()
                  .operation("issuePasswordReset")
                  .actorAccountId(identity.accountId())
                  .reason(reason)
                  .resource("accountId", accountId)
                  .build());
          return new IssuedResetCode(code, issued.code());
        },
        _ -> Optional.empty());
  }

  private void lockResetParticipants(AuthenticatedIdentity identity, UUID accountId) {
    var participantIds = Set.copyOf(List.of(identity.accountId(), accountId));
    var lockedIds =
        userAccountRepository.lockByIds(participantIds, properties.replacementLockTimeout());
    if (!lockedIds.contains(accountId)) {
      throw new MutationRejection(new CredentialRejections.AccountNotFound());
    }

    if (!lockedIds.contains(identity.accountId())) {
      throw new AccessDeniedException("Not allowed.");
    }
  }

  private Optional<CredentialRejections.IssueReset> resetRefusal(
      AuthenticatedIdentity identity, UUID accountId) {
    return switch (authorizationService.decide(
        identity, new Intent.IssuePasswordReset(accountId))) {
      case Decision.Allowed<?> _ -> Optional.empty();
      case Decision.Failed<?> _ -> throw new AuthorizationUnavailableException();
      case Decision.Denied<?>(var reason) ->
          switch (reason) {
            case REAUTHENTICATION_REQUIRED ->
                Optional.of(new CredentialRejections.ReauthenticationRequired());
            case POLICY -> {
              if (mayViewAccount(identity, accountId)) {
                throw new AccessDeniedException("Not allowed.");
              }

              yield Optional.of(new CredentialRejections.AccountNotFound());
            }
          };
    };
  }

  private boolean mayViewAccount(AuthenticatedIdentity identity, UUID accountId) {
    return authorizationService.isAllowed(
        identity, new Intent.ViewAccountAdministration(accountId));
  }

  private void requireIssuerStillAllowed(AuthenticatedIdentity identity) {
    if (!userAccountRepository.tryLockEnabledServerAdmin(identity.accountId())) {
      throw new AccessDeniedException("Not allowed.");
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  /** The raw code rides here once; it is never stored, logged, or queryable again. */
  public record IssuedInvitation(AccountInvitation invitation, String code) {

    @Override
    public String toString() {
      return "IssuedInvitation[invitation=%s, code=REDACTED]".formatted(invitation.getId());
    }
  }

  public record IssuedResetCode(PasswordResetCode resetCode, String code) {

    @Override
    public String toString() {
      return "IssuedResetCode[resetCode=%s, code=REDACTED]".formatted(resetCode.getId());
    }
  }

  @Builder(toBuilder = true)
  public record IssueInvitationWithNewProfileCommand(
      String recipientEmail,
      UUID householdId,
      HouseholdRole householdRole,
      String profileName,
      ProfileKind profileKind,
      Integer maximumAllowedRatingAge,
      UUID localManagerAccountId) {}

  @Builder(toBuilder = true)
  public record IssueInvitationForProfileCommand(
      String recipientEmail,
      UUID profileId,
      HouseholdRole householdRole,
      List<UUID> householdIdsToRequestAgain) {}

  public record AccountInvitationProfilePreview(
      UUID profileId,
      String profileName,
      UUID householdId,
      String householdName,
      List<AffectedHousehold> affectedHouseholds) {}

  public record AffectedHousehold(UUID householdId, String householdName) {}

  @Builder(toBuilder = true)
  public record IssueInvitationCommand(
      String recipientEmail,
      UUID householdId,
      HouseholdRole householdRole,
      AccountInvitationMode mode,
      UUID profileId,
      List<UUID> householdIdsToRequestAgain,
      String profileName,
      ProfileKind profileKind,
      Integer maximumAllowedRatingAge,
      UUID localManagerAccountId) {

    /** A restriction means supervision: Kid kind or any Content Ceiling. */
    public boolean restricted() {
      return Profile.isRestricted(profileKind, maximumAllowedRatingAge);
    }
  }
}
