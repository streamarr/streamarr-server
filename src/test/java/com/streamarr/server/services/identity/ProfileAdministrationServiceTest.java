package com.streamarr.server.services.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.auth.AccountInvitation;
import com.streamarr.server.domain.auth.AccountInvitationMode;
import com.streamarr.server.domain.auth.AccountInvitationStatus;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.ProfilePolicyTarget;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAccountInvitationRepository;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeHouseholdRepository;
import com.streamarr.server.fakes.FakeLanguagePreferenceRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeProfileHouseholdShareRepository;
import com.streamarr.server.fakes.FakeProfileManagerInvitationRepository;
import com.streamarr.server.fakes.FakeProfileManagerRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSecurityAuditEventRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerLifecycle;
import com.streamarr.server.services.auth.ProfilePinHasher;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfilePolicyTransition;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.identity.ProfileAdministrationService.CreateProfileCommand;
import com.streamarr.server.services.mutation.ConstraintViolationTranslator;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Profile administration errors and write rules tested with fakes: resource visibility per
 * mutation, the normalized transition written verbatim, PIN hashing before any transaction, the
 * would-lock preflight, and audits only for the break-glass and deletion winners.
 */
@Tag("UnitTest")
@DisplayName("Profile Administration Service Tests")
class ProfileAdministrationServiceTest {

  private final FakeProfileHouseholdShareRepository shares =
      new FakeProfileHouseholdShareRepository();

  private final CapturingEventPublisher shareEvents = new CapturingEventPublisher();
  private final FakeProfileRepository profiles = new FakeProfileRepository(shares);
  private final FakeProfileManagerRepository managers = new FakeProfileManagerRepository();
  private final CapturingEventPublisher managerEvents = new CapturingEventPublisher();
  private final FakeHouseholdRepository households = new FakeHouseholdRepository();
  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository(shares);
  private final FakeAccountInvitationRepository invitations = new FakeAccountInvitationRepository();
  private final FakeProfileManagerInvitationRepository managerInvitations =
      new FakeProfileManagerInvitationRepository();
  private final FakeSecurityAuditEventRepository audit = new FakeSecurityAuditEventRepository();
  private final FakeLanguagePreferenceRepository languagePreferences =
      new FakeLanguagePreferenceRepository(
          new FakeMovieRepository(),
          new FakeSeriesRepository(),
          new FakeSeasonRepository(),
          new FakeEpisodeRepository());
  private final FakeAuthorizationService authorization =
      new FakeAuthorizationService(AuthenticatedIdentityFixture.accountScopedBuilder().build());
  private final RecordingEncoder encoder = new RecordingEncoder();
  private final FakeTransactionManager transactionManager = new FakeTransactionManager();
  private final MutableClock clock = new MutableClock(new AtomicReference<>(Instant.now()));

  private final ProfileAdministrationService service =
      new ProfileAdministrationService(
          authorization,
          new ProfileAuthorityExplanation(authorization, profiles, accounts),
          profiles,
          new ProfileManagerLifecycle(managers, managerEvents),
          shares,
          new ProfileShareLifecycle(shares, shareEvents),
          new NotificationDismissals(shares, managerInvitations, shareEvents),
          households,
          accounts,
          invitations,
          new ProfileManagerInvitationLifecycle(managerInvitations, new CapturingEventPublisher()),
          managerInvitations,
          new LeavingManagerProposals(
              new ProfileManagerInvitationLifecycle(
                  managerInvitations, new CapturingEventPublisher()),
              new ProfileShareLifecycle(shares, shareEvents)),
          audit,
          languagePreferences,
          new ProfilePinHasher(encoder),
          new MutationTransactions(transactionManager, new ConstraintViolationTranslator()),
          clock);

  private Household household;

  @BeforeEach
  void setUp() {
    household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
  }

  @Test
  @DisplayName(
      "Should create a Profile with its relationships when an eligible creator requests it")
  void shouldCreateProfileWithRelationshipsWhenEligibleCreatorRequestsIt() {
    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("  Kai  ")
                .kind(ProfileKind.KID)
                .build());

    var created = outcome.fold(profile -> profile, rejections -> null);
    assertThat(created).isNotNull();
    assertThat(created.getName()).isEqualTo("Kai");
    assertThat(created.getKind()).isEqualTo(ProfileKind.KID);
    assertThat(shares.isActivelyShared(created.getId(), household.getId())).isTrue();
    assertThat(managers.existsByAccountIdAndProfileId(identity().accountId(), created.getId()))
        .isTrue();
  }

  @Test
  @DisplayName("Should grant the named local manager when a remote ServerAdmin creates")
  void shouldGrantNamedLocalManagerWhenRemoteServerAdminCreates() {
    var localManagerProfile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var localManager =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(household.getId())
                .householdRole(HouseholdRole.ADMIN)
                .personalProfileId(localManagerProfile.getId())
                .build());

    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .kind(ProfileKind.KID)
                .localManagerAccountId(localManager.getId())
                .build());

    var created = outcome.fold(profile -> profile, rejections -> null);
    assertThat(managers.existsByAccountIdAndProfileId(localManager.getId(), created.getId()))
        .isTrue();
    assertThat(managerEvents.getEventsOfType(ProfileManagerChangedEvent.class))
        .containsExactly(
            new ProfileManagerChangedEvent(created.getId(), identity().accountId()),
            new ProfileManagerChangedEvent(created.getId(), localManager.getId()));
  }

  @Test
  @DisplayName("Should default the Profile kind to Adult when creation omits it")
  void shouldDefaultProfileKindToAdultWhenCreationOmitsIt() {
    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .maximumAllowedRatingAge(12)
                .build());

    var created = outcome.fold(profile -> profile, _ -> null);
    assertThat(created).isNotNull();
    assertThat(created.getKind()).isEqualTo(ProfileKind.ADULT);
  }

  @Test
  @DisplayName("Should add the creator only once when it is also the named local manager")
  void shouldAddCreatorOnlyOnceWhenItIsAlsoNamedLocalManager() {
    var identity = identity();
    var personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    accounts.save(
        AccountFixture.defaultAccountBuilder()
            .id(identity.accountId())
            .householdId(household.getId())
            .householdRole(HouseholdRole.ADMIN)
            .personalProfileId(personal.getId())
            .build());

    var outcome =
        service.createProfile(
            identity,
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .kind(ProfileKind.KID)
                .localManagerAccountId(identity.accountId())
                .build());

    var created = outcome.fold(profile -> profile, _ -> null);
    assertThat(created).isNotNull();
    assertThat(managers.findByProfileId(created.getId())).hasSize(1);
  }

  @Test
  @DisplayName("Should reject a named local manager when it is not a HouseholdAdmin")
  void shouldRejectNamedLocalManagerWhenItIsNotHouseholdAdmin() {
    var personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var member =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(household.getId())
                .householdRole(HouseholdRole.MEMBER)
                .personalProfileId(personal.getId())
                .build());

    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .localManagerAccountId(member.getId())
                .build());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ManagerNotEligible.class);
  }

  @Test
  @DisplayName("Should reject a named local manager from another Household")
  void shouldRejectNamedLocalManagerWhenItBelongsToAnotherHousehold() {
    var otherHousehold = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(otherHousehold.getId()).build());
    var manager =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(otherHousehold.getId())
                .householdRole(HouseholdRole.ADMIN)
                .personalProfileId(personal.getId())
                .build());

    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .localManagerAccountId(manager.getId())
                .build());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ManagerNotEligible.class);
  }

  @Test
  @DisplayName("Should reject a named local manager whose Personal Profile is restricted")
  void shouldRejectNamedLocalManagerWhenPersonalProfileIsRestricted() {
    var personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .householdId(household.getId())
                .maximumAllowedRatingAge(12)
                .build());
    var manager =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(household.getId())
                .householdRole(HouseholdRole.ADMIN)
                .personalProfileId(personal.getId())
                .build());

    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .localManagerAccountId(manager.getId())
                .build());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ManagerNotEligible.class);
  }

  @Test
  @DisplayName("Should reject a named local manager whose Personal Profile is a Kid")
  void shouldRejectNamedLocalManagerWhenPersonalProfileIsKid() {
    var personal =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    var manager =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(household.getId())
                .householdRole(HouseholdRole.ADMIN)
                .personalProfileId(personal.getId())
                .build());

    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .localManagerAccountId(manager.getId())
                .build());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ManagerNotEligible.class);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = " ")
  @DisplayName("Should refuse creation when the Profile name is blank")
  void shouldRefuseCreationWhenProfileNameIsBlank(String name) {
    assertThat(rejectionOf(service.createProfile(identity(), create(household.getId(), name))))
        .isInstanceOf(ProfileRejections.ProfileNameRequired.class);
  }

  @Test
  @DisplayName("Should refuse creation when the Profile name has 101 characters")
  void shouldRefuseCreationWhenProfileNameHas101Characters() {
    var outcome = service.createProfile(identity(), create(household.getId(), "K".repeat(101)));

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNameRequired.class);
    assertThat(profiles.findByHouseholdId(household.getId())).isEmpty();
  }

  @Test
  @DisplayName("Should refuse creation when the Household is unknown")
  void shouldRefuseCreationWhenHouseholdIsUnknown() {
    assertThat(rejectionOf(service.createProfile(identity(), create(UUID.randomUUID(), "Kai"))))
        .isInstanceOf(ProfileRejections.HouseholdNotFound.class);
  }

  @Test
  @DisplayName("Should refuse creation when the named local manager is unknown")
  void shouldRefuseCreationWhenNamedLocalManagerIsUnknown() {
    assertThat(
            rejectionOf(
                service.createProfile(
                    identity(),
                    CreateProfileCommand.builder()
                        .householdId(household.getId())
                        .name("Kai")
                        .localManagerAccountId(UUID.randomUUID())
                        .build())))
        .isInstanceOf(ProfileRejections.ProfileManagerNotEligible.class);
  }

  @Test
  @DisplayName("Should reject a negative Content Ceiling when creating a Profile")
  void shouldRejectNegativeContentCeilingWhenCreatingProfile() {
    var outcome =
        service.createProfile(
            identity(),
            CreateProfileCommand.builder()
                .householdId(household.getId())
                .name("Kai")
                .maximumAllowedRatingAge(-1)
                .build());

    assertThat(rejectionOf(outcome))
        .isInstanceOf(ProfileRejections.MaximumAllowedRatingAgeInvalid.class);
    assertThat(profiles.count()).isZero();
    assertThat(transactionManager.commits()).isZero();
  }

  @Test
  @DisplayName("Should return not found or forbidden when Household visibility changes")
  void shouldReturnNotFoundOrForbiddenWhenHouseholdVisibilityChanges() {
    var identity = identity();
    var command = create(household.getId(), "Kai");

    authorization.denyAll();
    assertThat(rejectionOf(service.createProfile(identity, command)))
        .isInstanceOf(ProfileRejections.HouseholdNotFound.class);

    authorization.decideUnitWith(
        intent -> intent instanceof Intent.CreateProfile ? denied() : allowed());
    assertThatThrownBy(() -> service.createProfile(identity, command))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should answer unavailable when Household visibility cannot be decided")
  void shouldAnswerUnavailableWhenHouseholdVisibilityCannotBeDecided() {
    var identity = identity();
    var command = create(household.getId(), "Kai");
    authorization.decideUnitWith(
        intent -> intent instanceof Intent.ViewHouseholdAdministration ? undecided() : denied());

    assertThatThrownBy(() -> service.createProfile(identity, command))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName(
      "Should translate every known creation constraint when the database rejects creation")
  void shouldTranslateEveryKnownCreationConstraintWhenDatabaseRejectsCreation() {
    assertThat(creationRejectionFor("chk_household_profile_names_unique"))
        .isInstanceOf(ProfileRejections.ProfileNameTaken.class);
    assertThat(creationRejectionFor("chk_profile_home_anchor"))
        .isInstanceOf(ProfileRejections.EligibleManagerRequired.class);
    assertThat(creationRejectionFor("chk_restricted_account_holds_no_authority"))
        .isInstanceOf(ProfileRejections.ManagerNotEligible.class);
  }

  @Test
  @DisplayName("Should propagate an unknown creation constraint when the database rejects creation")
  void shouldPropagateUnknownCreationConstraintWhenDatabaseRejectsCreation() {
    var failingProfiles =
        new ConstraintFailingProfileRepository(
            shares, "chk_unexpected", ConstraintOperation.CREATE);
    var failingService = serviceWith(failingProfiles);
    var identity = identity();
    var command = create(household.getId(), "Kai");

    assertThatThrownBy(() -> failingService.createProfile(identity, command))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("Should write the normalized transition when authorization returns a decision value")
  void shouldWriteNormalizedTransitionWhenAuthorizationReturnsDecisionValue() {
    var profile =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT, 16, ProfilePolicyTransition.Classification.KIND_CHANGE)));

    var outcome = service.changeProfileKind(identity(), profile.getId(), ProfileKind.ADULT);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var written = profiles.findById(profile.getId()).orElseThrow();
    assertThat(written.getKind()).isEqualTo(ProfileKind.ADULT);
    assertThat(written.getMaximumAllowedRatingAge()).isEqualTo(16);
  }

  @Test
  @DisplayName("Should set the Content Ceiling when authorization normalizes the target")
  void shouldSetContentCeilingWhenAuthorizationNormalizesTarget() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT, 12, ProfilePolicyTransition.Classification.ORDINARY_EDIT)));

    var outcome = service.setProfileContentCeiling(identity(), profile.getId(), 12);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.findById(profile.getId()).orElseThrow().getMaximumAllowedRatingAge())
        .isEqualTo(12);
  }

  @Test
  @DisplayName(
      "Should leave a share request to the expiry sweep when it expires while its sender is checked")
  void shouldLeaveAShareRequestToTheExpirySweepWhenItExpiresWhileItsSenderIsChecked() {
    var profile = profileWithAContentCeiling();
    var shareRequest = waitingShareRequestFor(profile);
    allowLiftingTheLastRestriction();
    authorization.decideForAccountWith(_ -> {
      clock.advance(Duration.ofHours(1));
      return new Decision.Denied<>(Decision.DenialReason.POLICY);
    });

    var outcome = service.removeProfileContentCeiling(identity(), profile.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var stored = shares.findById(shareRequest.getId()).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo(ProfileShareStatus.PENDING);
    assertThat(stored.statusAt(clock.instant())).isEqualTo(ProfileShareStatus.EXPIRED);
  }

  @Test
  @DisplayName(
      "Should fail the change and withdraw no share request when a sender cannot be checked")
  void shouldFailTheChangeAndWithdrawNoShareRequestWhenASenderCannotBeChecked() {
    var profile = profileWithAContentCeiling();
    var shareRequest = waitingShareRequestFor(profile);
    allowLiftingTheLastRestriction();
    authorization.decideForAccountWith(
        _ -> new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    var identity = identity();
    var profileId = profile.getId();

    assertThatThrownBy(() -> service.removeProfileContentCeiling(identity, profileId))
        .isInstanceOf(AuthorizationUnavailableException.class);

    assertThat(transactionManager.rollbacks()).isEqualTo(1);
    assertThat(shares.findById(shareRequest.getId()).orElseThrow().getStatus())
        .isEqualTo(ProfileShareStatus.PENDING);
  }

  @Test
  @DisplayName("Should withdraw a share request without a sender when the Profile is unrestricted")
  void shouldWithdrawAShareRequestWithoutASenderWhenTheProfileIsUnrestricted() {
    var profile = profileWithAContentCeiling();
    var shareRequest = waitingShareRequestFor(profile);
    shareRequest.setRequestedByAccountId(null);
    shares.save(shareRequest);
    allowLiftingTheLastRestriction();

    var outcome = service.removeProfileContentCeiling(identity(), profile.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(shares.findById(shareRequest.getId()).orElseThrow().getStatus())
        .isEqualTo(ProfileShareStatus.INVALIDATED);
  }

  @Test
  @DisplayName("Should check no sender again when the Profile stays restricted")
  void shouldCheckNoSenderAgainWhenTheProfileStaysRestricted() {
    var profile = profileWithAContentCeiling();
    var shareRequest = waitingShareRequestFor(profile);
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT, 16, ProfilePolicyTransition.Classification.ORDINARY_EDIT)));
    authorization.decideForAccountWith(
        _ -> new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));

    var outcome = service.setProfileContentCeiling(identity(), profile.getId(), 16);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(shares.findById(shareRequest.getId()).orElseThrow().getStatus())
        .isEqualTo(ProfileShareStatus.PENDING);
  }

  @Test
  @DisplayName("Should require reauthentication when a policy change needs renewed credentials")
  void shouldReportMissingCeremonyWhenPolicyChangeNeedsReauthentication() {
    var profile =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    authorization.decidePolicyWith(
        _ -> new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED));

    var outcome = service.changeProfileKind(identity(), profile.getId(), ProfileKind.ADULT);

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ReauthenticationRequired.class);
    assertThat(profiles.findById(profile.getId()).orElseThrow().getKind())
        .isEqualTo(ProfileKind.KID);
  }

  @Test
  @DisplayName("Should fail closed when a policy-change decision is unavailable")
  void shouldFailClosedWhenPolicyChangeDecisionIsUnavailable() {
    var profile =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    authorization.failWith(Decision.FailureCause.ENGINE_FAILURE);
    var identity = identity();
    var profileId = profile.getId();

    assertThatThrownBy(() -> service.changeProfileKind(identity, profileId, ProfileKind.ADULT))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName("Should hide or forbid a policy denial when Profile visibility changes")
  void shouldHideOrForbidPolicyDenialWhenProfileVisibilityChanges() {
    var profile =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    var identity = identity();
    var profileId = profile.getId();
    authorization.decidePolicyWith(_ -> new Decision.Denied<>(Decision.DenialReason.POLICY));

    assertThatThrownBy(() -> service.changeProfileKind(identity, profileId, ProfileKind.ADULT))
        .isInstanceOf(AccessDeniedException.class);

    authorization.denyAll();
    assertThat(rejectionOf(service.changeProfileKind(identity, profileId, ProfileKind.ADULT)))
        .isInstanceOf(ProfileRejections.ProfileNotFound.class);
  }

  @Test
  @DisplayName("Should return not found when an allowed policy write loses the Profile")
  void shouldReturnNotFoundWhenAllowedPolicyWriteLosesProfile() {
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT, null, ProfilePolicyTransition.Classification.KIND_CHANGE)));

    var outcome = service.changeProfileKind(identity(), UUID.randomUUID(), ProfileKind.ADULT);

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
  }

  @Test
  @DisplayName("Should translate every known policy constraint when the database rejects the write")
  void shouldTranslateEveryKnownPolicyConstraintWhenDatabaseRejectsWrite() {
    assertThat(policyRejectionFor("chk_profile_home_anchor"))
        .isInstanceOf(ProfileRejections.EligibleManagerRequired.class);
    assertThat(policyRejectionFor("chk_restricted_account_holds_no_authority"))
        .isInstanceOf(ProfileRejections.RestrictedAccountAuthority.class);
    assertThat(policyRejectionFor("chk_hosting_household_retains_eligible_admin"))
        .isInstanceOf(ProfileRejections.HostingHouseholdLacksEligibleAdmin.class);
  }

  @Test
  @DisplayName("Should propagate an unknown policy constraint when the database rejects the write")
  void shouldPropagateUnknownPolicyConstraintWhenDatabaseRejectsWrite() {
    var failingProfiles =
        new ConstraintFailingProfileRepository(
            shares, "chk_unexpected", ConstraintOperation.POLICY);
    var profile =
        failingProfiles.save(
            ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    var failingService = serviceWith(failingProfiles);
    allowPolicyTransition();
    var identity = identity();
    var profileId = profile.getId();

    assertThatThrownBy(
            () -> failingService.changeProfileKind(identity, profileId, ProfileKind.ADULT))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("Should set the picture when an ordinary edit is allowed")
  void shouldSetPictureWhenOrdinaryEditIsAllowed() {
    var profile =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());

    var outcome = service.setProfilePicture(identity(), profile.getId(), "kai.png");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.findById(profile.getId()).orElseThrow().getPicture()).isEqualTo("kai.png");
  }

  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource({
    "RESTRICT_SOVEREIGN_ADULT, true",
    "LIFT_FINAL_RESTRICTION, true",
    "ORDINARY_EDIT, false",
    "KIND_CHANGE, false"
  })
  @DisplayName(
      "Should announce the Profile's own Account only when it starts or stops managing the Profile")
  void shouldAnnounceTheOwnAccountOnlyWhenItStartsOrStopsManagingTheProfile(
      ProfilePolicyTransition.Classification classification, boolean announced) {
    var own = accounts.save(AccountFixture.defaultAccountBuilder().build());
    var personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .id(own.getPersonalProfileId())
                .householdId(own.getHouseholdId())
                .build());
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(new ProfilePolicyTransition(ProfileKind.ADULT, 12, classification)));

    var outcome = service.setProfileContentCeiling(identity(), personal.getId(), 12);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(managerEvents.getEventsOfType(ProfileManagerChangedEvent.class))
        .isEqualTo(
            announced
                ? List.of(new ProfileManagerChangedEvent(personal.getId(), own.getId()))
                : List.of());
  }

  @Test
  @DisplayName("Should clear the Content Ceiling when an ordinary edit is allowed")
  void shouldClearContentCeilingWhenOrdinaryEditIsAllowed() {
    var profile =
        profiles.save(
            ProfileFixture.kidProfileBuilder()
                .householdId(household.getId())
                .maximumAllowedRatingAge(12)
                .build());
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.KID, null, ProfilePolicyTransition.Classification.ORDINARY_EDIT)));

    var outcome = service.removeProfileContentCeiling(identity(), profile.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.findById(profile.getId()).orElseThrow().getMaximumAllowedRatingAge())
        .isNull();
  }

  @Test
  @DisplayName("Should reject a negative Content Ceiling before authorization when setting it")
  void shouldRejectNegativeContentCeilingBeforeAuthorizationWhenSettingIt() {
    var profile =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());

    var outcome = service.setProfileContentCeiling(identity(), profile.getId(), -1);

    assertThat(rejectionOf(outcome))
        .isInstanceOf(ProfileRejections.MaximumAllowedRatingAgeInvalid.class);
    assertThat(authorization.recordedIntents()).isEmpty();
    assertThat(transactionManager.commits()).isZero();
    assertThat(profiles.findById(profile.getId()).orElseThrow().getMaximumAllowedRatingAge())
        .isNull();
  }

  @ParameterizedTest
  @MethodSource("namesNoProfileMayHave")
  @DisplayName("Should reject a blank or too long name without writing when renaming a Profile")
  void shouldRejectBlankOrTooLongNameWithoutWritingWhenRenamingProfile(String name) {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var originalName = profile.getName();

    var outcome = service.renameProfile(identity(), profile.getId(), name);

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNameRequired.class);
    assertThat(profiles.findById(profile.getId()).orElseThrow().getName()).isEqualTo(originalName);
    assertThat(transactionManager.commits()).isZero();
  }

  private static Stream<String> namesNoProfileMayHave() {
    return Stream.of("   ", "K".repeat(101));
  }

  @Test
  @DisplayName("Should trim and rename a Profile when the edit is allowed")
  void shouldTrimAndRenameProfileWhenEditIsAllowed() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var outcome = service.renameProfile(identity(), profile.getId(), "  Kai  ");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.findById(profile.getId()).orElseThrow().getName()).isEqualTo("Kai");
  }

  @Test
  @DisplayName("Should translate the unique-name constraint when the database rejects a rename")
  void shouldTranslateUniqueNameConstraintWhenDatabaseRejectsRename() {
    var failingProfiles =
        new ConstraintFailingProfileRepository(
            shares, "chk_household_profile_names_unique", ConstraintOperation.RENAME);
    var profile =
        failingProfiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var outcome = serviceWith(failingProfiles).renameProfile(identity(), profile.getId(), "Kai");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNameTaken.class);
  }

  @Test
  @DisplayName("Should return not found when renaming a missing Profile")
  void shouldReturnNotFoundWhenRenamingMissingProfile() {
    var outcome = service.renameProfile(identity(), UUID.randomUUID(), "Kai");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(transactionManager.rollbacks()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should return not found when a policy change targets a missing Profile")
  void shouldReturnNotFoundWhenPolicyChangeTargetsMissingProfile() {
    var outcome = service.changeProfileKind(identity(), UUID.randomUUID(), ProfileKind.KID);

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
  }

  @Test
  @DisplayName("Should return not found when setting a picture on a missing Profile")
  void shouldReturnNotFoundWhenSettingPictureOnMissingProfile() {
    var outcome = service.setProfilePicture(identity(), UUID.randomUUID(), "kai.png");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(transactionManager.rollbacks()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should hide or forbid ordinary edits when Profile visibility changes")
  void shouldHideOrForbidOrdinaryEditsWhenProfileVisibilityChanges() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var identity = identity();
    var profileId = profile.getId();
    authorization.decideUnitWith(
        intent -> intent instanceof Intent.RenameProfile ? denied() : allowed());

    assertThatThrownBy(() -> service.renameProfile(identity, profileId, "Kai"))
        .isInstanceOf(AccessDeniedException.class);

    authorization.denyAll();
    assertThat(rejectionOf(service.renameProfile(identity, profileId, "Kai")))
        .isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(rejectionOf(service.setProfilePicture(identity, profileId, "kai.png")))
        .isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(rejectionOf(service.setProfilePin(identity, profileId, "4242")))
        .isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(rejectionOf(service.removeProfilePin(identity, profileId)))
        .isInstanceOf(ProfileRejections.ProfileNotFound.class);
  }

  @Test
  @DisplayName("Should refuse a malformed PIN before hashing or writing when setting it")
  void shouldRefuseMalformedPinBeforeHashingOrWritingWhenSettingIt() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    assertThat(rejectionOf(service.setProfilePin(identity(), profile.getId(), "abc")))
        .isInstanceOf(ProfileRejections.PinMalformed.class);
    assertThat(encoder.encodedValues()).isEmpty();
    assertThat(transactionManager.commits()).isZero();
    assertThat(profiles.findById(profile.getId()).orElseThrow().getPinHash()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"123", "123456789", "12a4"})
  @DisplayName("Should reject a PIN when it falls outside the four-to-eight-digit boundary")
  void shouldRejectPinWhenOutsideFourToEightDigitBoundary(String pin) {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    assertThat(rejectionOf(service.setProfilePin(identity(), profile.getId(), pin)))
        .isInstanceOf(ProfileRejections.PinMalformed.class);
    assertThat(encoder.encodedValues()).isEmpty();
    assertThat(profiles.findById(profile.getId()).orElseThrow().getPinHash()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"1234", "12345678"})
  @DisplayName("Should accept and hash a PIN outside a transaction when it is on a valid boundary")
  void shouldAcceptAndHashPinOutsideTransactionWhenOnValidBoundary(String pin) {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var outcome = service.setProfilePin(identity(), profile.getId(), pin);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var stored = profiles.findById(profile.getId()).orElseThrow().getPinHash();
    assertThat(stored).isNotBlank().isNotEqualTo(pin).doesNotContain(pin);
    assertThat(encoder.encodedValues()).containsExactly(pin);
    assertThat(encoder.transactionStates()).containsExactly(false);
    assertThat(transactionManager.commits()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should return not found before hashing when setting a PIN on a missing Profile")
  void shouldReturnNotFoundBeforeHashingWhenSettingPinOnMissingProfile() {
    var outcome = service.setProfilePin(identity(), UUID.randomUUID(), "4242");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(encoder.encodedValues()).isEmpty();
    assertThat(transactionManager.rollbacks()).isZero();
  }

  @Test
  @DisplayName("Should return not found when removing the PIN from a missing Profile")
  void shouldReturnNotFoundWhenRemovingPinFromMissingProfile() {
    var outcome = service.removeProfilePin(identity(), UUID.randomUUID());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(transactionManager.rollbacks()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should refuse removing a PIN when the safety rule still requires it")
  void shouldRefuseRemovingPinWhenSafetyRuleStillRequiresIt() {
    var adult =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .householdId(household.getId())
                .pinHash("hash")
                .build());
    var kid =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    shares.share(adult.getId(), household.getId(), false);
    shares.share(kid.getId(), household.getId(), false);

    var outcome = service.removeProfilePin(identity(), adult.getId());

    var rejection = rejectionOf(outcome);
    assertThat(rejection).isInstanceOf(ProfileRejections.WouldLockProfile.class);
    var wouldLock = (ProfileRejections.WouldLockProfile) rejection;
    assertThat(wouldLock.household()).map(Household::getId).contains(household.getId());
    assertThat(profiles.findById(adult.getId()).orElseThrow().getPinHash()).isEqualTo("hash");
  }

  @Test
  @DisplayName("Should refuse removing a PIN when another shared Household requires it")
  void shouldRefuseRemovingPinWhenAnotherSharedHouseholdRequiresIt() {
    var otherHousehold = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var adult =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .householdId(household.getId())
                .pinHash("hash")
                .build());
    var otherHouseholdKid =
        profiles.save(
            ProfileFixture.kidProfileBuilder().householdId(otherHousehold.getId()).build());
    shares.share(adult.getId(), household.getId(), false);
    shares.share(adult.getId(), otherHousehold.getId(), false);
    shares.share(otherHouseholdKid.getId(), otherHousehold.getId(), false);

    var rejection = rejectionOf(service.removeProfilePin(identity(), adult.getId()));

    assertThat(rejection).isInstanceOf(ProfileRejections.WouldLockProfile.class);
    var wouldLock = (ProfileRejections.WouldLockProfile) rejection;
    assertThat(wouldLock.household()).map(Household::getId).contains(otherHousehold.getId());
    assertThat(profiles.findById(adult.getId()).orElseThrow().getPinHash()).isEqualTo("hash");
  }

  @Test
  @DisplayName(
      "Should withhold the Household when the caller may not use it and does not manage the"
          + " Profile")
  void shouldWithholdTheHouseholdWhenTheCallerMayNotUseItAndDoesNotManageTheProfile() {
    var otherHousehold = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var kid =
        profiles.save(
            ProfileFixture.kidProfileBuilder()
                .householdId(otherHousehold.getId())
                .maximumAllowedRatingAge(13)
                .pinHash("hash")
                .build());
    var stricterKid =
        profiles.save(
            ProfileFixture.kidProfileBuilder()
                .householdId(otherHousehold.getId())
                .maximumAllowedRatingAge(10)
                .build());
    shares.share(kid.getId(), otherHousehold.getId(), false);
    shares.share(kid.getId(), household.getId(), false);
    shares.share(stricterKid.getId(), otherHousehold.getId(), false);
    authorization.decideUnitWith(
        intent -> intent instanceof Intent.ViewProfileManagers ? denied() : allowed());

    var rejection = rejectionOf(service.removeProfilePin(identity(), kid.getId()));

    assertThat(((ProfileRejections.WouldLockProfile) rejection).household()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the PIN when visibility of the requiring Household cannot be decided")
  void shouldKeepPinWhenVisibilityOfRequiringHouseholdCannotBeDecided() {
    var otherHousehold = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var adult =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .householdId(otherHousehold.getId())
                .pinHash("hash")
                .build());
    var kid =
        profiles.save(
            ProfileFixture.kidProfileBuilder().householdId(otherHousehold.getId()).build());
    shares.share(adult.getId(), otherHousehold.getId(), false);
    shares.share(kid.getId(), otherHousehold.getId(), false);
    authorization.decideUnitWith(
        intent -> intent instanceof Intent.ViewProfileManagers ? undecided() : allowed());
    var identity = identity();
    var profileId = adult.getId();

    assertThatThrownBy(() -> service.removeProfilePin(identity, profileId))
        .isInstanceOf(AuthorizationUnavailableException.class);
    assertThat(profiles.findById(profileId).orElseThrow().getPinHash()).isEqualTo("hash");
  }

  @Test
  @DisplayName("Should remove the PIN when no Household's safety rule requires it")
  void shouldRemovePinWhenNoHouseholdSafetyRuleRequiresIt() {
    var adult =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .householdId(household.getId())
                .pinHash("hash")
                .build());
    shares.share(adult.getId(), household.getId(), false);

    var outcome = service.removeProfilePin(identity(), adult.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.findById(adult.getId()).orElseThrow().getPinHash()).isNull();
  }

  @Test
  @DisplayName("Should audit the administrative PIN reset with its reason when it succeeds")
  void shouldAuditAdministrativePinResetWithReasonWhenItSucceeds() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var outcome =
        service.administrativelyResetProfilePin(
            identity(), profile.getId(), "4242", "locked out kid");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(audit.entries()).hasSize(1);
    assertThat(audit.entries().getFirst().operation()).isEqualTo("administrativelyResetProfilePin");
    assertThat(audit.entries().getFirst().reason()).isEqualTo("locked out kid");
  }

  @Test
  @DisplayName("Should refuse a malformed PIN before hashing or auditing an administrative reset")
  void shouldRefuseMalformedPinBeforeHashingOrAuditingAdministrativeReset() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var rejection =
        rejectionOf(
            service.administrativelyResetProfilePin(
                identity(), profile.getId(), "12a4", "locked out"));

    assertThat(rejection).isInstanceOf(ProfileRejections.PinMalformed.class);
    assertThat(encoder.encodedValues()).isEmpty();
    assertThat(transactionManager.commits()).isZero();
    assertThat(profiles.findById(profile.getId()).orElseThrow().getPinHash()).isNull();
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should return not found without auditing when administratively resetting a missing Profile PIN")
  void shouldReturnNotFoundWithoutAuditingWhenAdministrativelyResettingMissingProfilePin() {
    var outcome =
        service.administrativelyResetProfilePin(
            identity(), UUID.randomUUID(), "4242", "locked out");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(audit.entries()).isEmpty();
    assertThat(transactionManager.rollbacks()).isZero();
  }

  @Test
  @DisplayName("Should hide a denied administrative PIN reset when the Profile may not be viewed")
  void shouldHideDeniedAdministrativePinResetWhenProfileMayNotBeViewed() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.denyAll();

    var outcome =
        service.administrativelyResetProfilePin(identity(), profile.getId(), "4242", "locked out");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(encoder.encodedValues()).isEmpty();
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName("Should report reauthentication when an administrative PIN reset requires it")
  void shouldReportReauthenticationWhenAdministrativePinResetRequiresIt() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.AdministrativelyResetProfilePin
            ? new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED)
            : allowed());

    var outcome =
        service.administrativelyResetProfilePin(identity(), profile.getId(), "4242", "locked out");

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ReauthenticationRequired.class);
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName("Should require a reason before deciding an administrative PIN reset")
  void shouldRequireReasonBeforeDecidingAdministrativePinReset() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var rejection =
        rejectionOf(
            service.administrativelyResetProfilePin(identity(), profile.getId(), "4242", " "));

    assertThat(rejection).isInstanceOf(ProfileRejections.ReasonRequired.class);
    assertThat(authorization.recordedIntents()).isEmpty();
  }

  @Test
  @DisplayName("Should delete the Profile and audit once when deletion succeeds")
  void shouldDeleteProfileAndAuditOnceWhenDeletionSucceeds() {
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    var outcome = service.deleteProfile(identity(), orphan.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.findById(orphan.getId())).isEmpty();
    assertThat(audit.entries())
        .extracting(entry -> entry.operation())
        .containsExactly("deleteProfile");
  }

  @Test
  @DisplayName("Should announce every share of the Profile when deletion succeeds")
  void shouldAnnounceEveryShareOfTheProfileWhenDeletionSucceeds() {
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var home = shares.share(orphan.getId(), household.getId(), false);

    service.deleteProfile(identity(), orphan.getId());

    assertThat(shareEvents.getEventsOfType(ProfileShareChangedEvent.class))
        .extracting(ProfileShareChangedEvent::share)
        .containsExactly(ChangedShare.of(home));
  }

  @Test
  @DisplayName("Should return not found without auditing when deleting a missing Profile")
  void shouldReturnNotFoundWithoutAuditingWhenDeletingMissingProfile() {
    var outcome = service.deleteProfile(identity(), UUID.randomUUID());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotFound.class);
    assertThat(audit.entries()).isEmpty();
    assertThat(transactionManager.rollbacks()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should require reauthentication when deletion needs renewed credentials")
  void shouldReportReauthenticationWhenDeletionRequiresFreshCeremony() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.DeleteProfile
            ? new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED)
            : allowed());

    var outcome = service.deleteProfile(identity(), profile.getId());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ReauthenticationRequired.class);
    assertThat(profiles.findById(profile.getId())).isPresent();
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName("Should invalidate only pending LINK invitations when the Profile is deleted")
  void shouldInvalidateOnlyPendingLinkInvitationsWhenProfileIsDeleted() {
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var invitation =
        invitations.save(
            AccountInvitation.builder()
                .recipientEmail("joe@example.com")
                .householdId(household.getId())
                .householdName("Home")
                .householdRole(HouseholdRole.MEMBER)
                .mode(AccountInvitationMode.LINK)
                .profileId(orphan.getId())
                .profileName("Joe")
                .profileKind(ProfileKind.ADULT)
                .issuerAccountId(UUID.randomUUID())
                .expiresAt(Instant.now().plusSeconds(3600))
                .publicId("pub")
                .secretDigest(new byte[] {1})
                .build());
    var decided =
        invitations.save(
            invitation.toBuilder()
                .id(null)
                .status(AccountInvitationStatus.ACCEPTED)
                .publicId("accepted")
                .build());

    service.deleteProfile(identity(), orphan.getId());

    assertThat(invitations.findById(invitation.getId()).orElseThrow().getStatus())
        .isEqualTo(AccountInvitationStatus.INVALIDATED);
    assertThat(invitations.findById(decided.getId()).orElseThrow().getStatus())
        .isEqualTo(AccountInvitationStatus.ACCEPTED);
  }

  @Test
  @DisplayName("Should refuse to delete the Profile when an invitation to manage it waits")
  void shouldRefuseToDeleteTheProfileWhenAnInvitationToManageItWaits() {
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var invitation =
        managerInvitations.save(
            ProfileManagerInvitation.builder()
                .profileId(orphan.getId())
                .profileName("Joe")
                .inviterAccountId(UUID.randomUUID())
                .inviterDisplayName("Inviter")
                .recipientAccountId(UUID.randomUUID())
                .recipientEmail("recipient@example.com")
                .expiresAt(Instant.now().plusSeconds(3600))
                .publicId("manager-pub")
                .secretDigest(new byte[] {1})
                .build());

    var outcome = service.deleteProfile(identity(), orphan.getId());

    assertThat(rejectionOf(outcome)).isInstanceOf(ProfileRejections.ProfileNotDeletable.class);
    assertThat(profiles.findById(orphan.getId())).isPresent();
    assertThat(managerInvitations.findById(invitation.getId()).orElseThrow().getStatus())
        .isEqualTo(ProfileManagerInvitationStatus.PENDING);
  }

  @Test
  @DisplayName(
      "Should invalidate pending manager invitations for the recipient alone when it becomes"
          + " restricted")
  void shouldInvalidatePendingManagerInvitationsForTheRecipientAloneWhenItBecomesRestricted() {
    var member = accounts.save(AccountFixture.defaultAccountBuilder().build());
    var personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .id(member.getPersonalProfileId())
                .householdId(member.getHouseholdId())
                .build());
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var invitation =
        managerInvitations.save(
            ProfileManagerInvitation.builder()
                .profileId(orphan.getId())
                .profileName("Joe")
                .inviterAccountId(UUID.randomUUID())
                .inviterDisplayName("Inviter")
                .recipientAccountId(member.getId())
                .recipientEmail(member.getEmail())
                .expiresAt(Instant.now().plusSeconds(3600))
                .publicId("restricting-pub")
                .secretDigest(new byte[] {1})
                .build());

    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT,
                12,
                ProfilePolicyTransition.Classification.RESTRICT_SOVEREIGN_ADULT)));
    service.setProfileContentCeiling(identity(), personal.getId(), 12);

    // Eligibility ends with the restriction: the recipient can no longer answer, while to the
    // Profile's managers the invitation still waits (ADR 0024 §Invitations).
    var stored = managerInvitations.findById(invitation.getId()).orElseThrow();
    assertThat(stored.statusToItsAccountAt(Instant.now()))
        .isEqualTo(ProfileManagerInvitationStatus.INVALIDATED);
    assertThat(stored.statusAt(Instant.now())).isEqualTo(ProfileManagerInvitationStatus.PENDING);
  }

  @Test
  @DisplayName("Should hide a deletion refusal when the caller cannot view the Profile")
  void shouldHideDeletionRefusalWhenCallerCannotViewProfile() {
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());

    authorization.decideUnitWith(
        intent -> intent instanceof Intent.DeleteProfile ? denied() : allowed());
    assertThat(rejectionOf(service.deleteProfile(identity(), orphan.getId())))
        .isInstanceOf(ProfileRejections.ProfileNotDeletable.class);

    authorization.denyAll();
    assertThat(rejectionOf(service.deleteProfile(identity(), orphan.getId())))
        .isInstanceOf(ProfileRejections.ProfileNotFound.class);
  }

  @Test
  @DisplayName("Should fail closed when an ordinary edit unexpectedly requires reauthentication")
  void shouldFailClosedWhenOrdinaryEditUnexpectedlyRequiresReauthentication() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.RenameProfile
            ? new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED)
            : allowed());
    var identity = identity();
    var profileId = profile.getId();

    assertThatThrownBy(() -> service.renameProfile(identity, profileId, "Kai"))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName("Should fail closed when an ordinary edit decision is unavailable")
  void shouldFailClosedWhenOrdinaryEditDecisionIsUnavailable() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.failWith(Decision.FailureCause.ENGINE_FAILURE);
    var identity = identity();
    var profileId = profile.getId();

    assertThatThrownBy(() -> service.renameProfile(identity, profileId, "Kai"))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName("Should answer unavailable when Profile visibility cannot be decided")
  void shouldAnswerUnavailableWhenProfileVisibilityCannotBeDecided() {
    var profile =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    authorization.decideUnitWith(
        intent -> intent instanceof Intent.ViewProfileAdministration ? undecided() : denied());
    var identity = identity();
    var profileId = profile.getId();

    assertThatThrownBy(() -> service.renameProfile(identity, profileId, "Kai"))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  private Object creationRejectionFor(String constraint) {
    var failingProfiles =
        new ConstraintFailingProfileRepository(shares, constraint, ConstraintOperation.CREATE);
    return rejectionOf(
        serviceWith(failingProfiles).createProfile(identity(), create(household.getId(), "Kai")));
  }

  private Object policyRejectionFor(String constraint) {
    var failingProfiles =
        new ConstraintFailingProfileRepository(shares, constraint, ConstraintOperation.POLICY);
    var profile =
        failingProfiles.save(
            ProfileFixture.kidProfileBuilder().householdId(household.getId()).build());
    allowPolicyTransition();
    return rejectionOf(
        serviceWith(failingProfiles)
            .changeProfileKind(identity(), profile.getId(), ProfileKind.ADULT));
  }

  private ProfileHouseholdShare waitingShareRequestFor(Profile profile) {
    return shares.save(
        ProfileHouseholdShare.builder()
            .profileId(profile.getId())
            .householdId(UUID.randomUUID())
            .status(ProfileShareStatus.PENDING)
            .requestedByAccountId(UUID.randomUUID())
            .expiresAt(clock.instant().plus(Duration.ofMinutes(30)))
            .build());
  }

  private Profile profileWithAContentCeiling() {
    return profiles.save(
        ProfileFixture.defaultProfileBuilder()
            .householdId(household.getId())
            .maximumAllowedRatingAge(12)
            .build());
  }

  private void allowLiftingTheLastRestriction() {
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT,
                null,
                ProfilePolicyTransition.Classification.LIFT_FINAL_RESTRICTION)));
  }

  private void allowPolicyTransition() {
    authorization.decidePolicyWith(_ ->
        new Decision.Allowed<>(
            new ProfilePolicyTransition(
                ProfileKind.ADULT, null, ProfilePolicyTransition.Classification.KIND_CHANGE)));
  }

  private ProfileAdministrationService serviceWith(ProfileRepository profileRepository) {
    return new ProfileAdministrationService(
        authorization,
        new ProfileAuthorityExplanation(authorization, profileRepository, accounts),
        profileRepository,
        new ProfileManagerLifecycle(managers, managerEvents),
        shares,
        new ProfileShareLifecycle(shares, shareEvents),
        new NotificationDismissals(shares, managerInvitations, shareEvents),
        households,
        accounts,
        invitations,
        new ProfileManagerInvitationLifecycle(managerInvitations, new CapturingEventPublisher()),
        managerInvitations,
        new LeavingManagerProposals(
            new ProfileManagerInvitationLifecycle(
                managerInvitations, new CapturingEventPublisher()),
            new ProfileShareLifecycle(shares, shareEvents)),
        audit,
        languagePreferences,
        new ProfilePinHasher(encoder),
        new MutationTransactions(transactionManager, new ConstraintViolationTranslator()),
        clock);
  }

  private AuthenticatedIdentity identity() {
    return authorization.currentIdentity();
  }

  private static CreateProfileCommand create(UUID householdId, String name) {
    return CreateProfileCommand.builder().householdId(householdId).name(name).build();
  }

  private static Object rejectionOf(Outcome<?, ?> outcome) {
    return switch (outcome) {
      case Outcome.Rejected<?, ?>(var rejections) -> rejections.getFirst();
      case Outcome.Accepted<?, ?> accepted ->
          throw new AssertionError("expected a rejection but got " + accepted);
    };
  }

  private static Decision<AuthorizationUnit> allowed() {
    return new Decision.Allowed<>(AuthorizationUnit.INSTANCE);
  }

  private static Decision<AuthorizationUnit> denied() {
    return new Decision.Denied<>(Decision.DenialReason.POLICY);
  }

  private static Decision<AuthorizationUnit> undecided() {
    return new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE);
  }

  private static DataIntegrityViolationException violation(String constraint) {
    var message = "violated constraint \"" + constraint + "\"";
    return new DataIntegrityViolationException(
        message,
        new ConstraintViolationException(message, new SQLException(message, "23514"), constraint));
  }

  private enum ConstraintOperation {
    CREATE,
    RENAME,
    POLICY
  }

  private static final class ConstraintFailingProfileRepository extends FakeProfileRepository {

    private final String constraint;
    private final ConstraintOperation operation;

    private ConstraintFailingProfileRepository(
        FakeProfileHouseholdShareRepository shares,
        String constraint,
        ConstraintOperation operation) {
      super(shares);
      this.constraint = constraint;
      this.operation = operation;
    }

    @Override
    public <S extends Profile> S saveAndFlush(S entity) {
      if (operation == ConstraintOperation.CREATE) {
        throw violation(constraint);
      }

      return super.saveAndFlush(entity);
    }

    @Override
    public boolean tryRename(UUID profileId, String name) {
      if (operation == ConstraintOperation.RENAME) {
        throw violation(constraint);
      }

      return super.tryRename(profileId, name);
    }

    @Override
    public boolean tryApplyPolicy(UUID profileId, ProfilePolicyTarget target) {
      if (operation == ConstraintOperation.POLICY) {
        throw violation(constraint);
      }

      return super.tryApplyPolicy(profileId, target);
    }
  }

  private static final class RecordingEncoder implements PasswordEncoder {

    private final List<String> encodedValues = new ArrayList<>();
    private final List<Boolean> transactionStates = new ArrayList<>();

    List<String> encodedValues() {
      return List.copyOf(encodedValues);
    }

    List<Boolean> transactionStates() {
      return List.copyOf(transactionStates);
    }

    @Override
    public String encode(CharSequence rawPassword) {
      encodedValues.add(rawPassword.toString());
      transactionStates.add(TransactionSynchronizationManager.isActualTransactionActive());
      return encodedPin(rawPassword);
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      return encodedPassword.equals(encodedPin(rawPassword));
    }

    private static String encodedPin(CharSequence rawPassword) {
      return "encoded-pin-" + rawPassword.length();
    }
  }
}
