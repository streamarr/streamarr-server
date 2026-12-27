package com.streamarr.server.services.authorization.cedar;

import static com.streamarr.server.fixtures.ProfileHouseholdShareFixture.activeShareBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cedarpolicy.BasicAuthorizationEngine;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.DeviceRegistration;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.FakeAuthSessionRepository;
import com.streamarr.server.fakes.FakeDeviceRegistrationRepository;
import com.streamarr.server.fakes.FakeProfileHouseholdShareRepository;
import com.streamarr.server.fakes.FakeProfileManagerInvitationRepository;
import com.streamarr.server.fakes.FakeProfileManagerRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.TokenScope;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfilePolicyTransition;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * The viewing and read policies against the real engine and the real contributors over fakes: every
 * permit has its allow case, its deny case, and its missing-relationship case.
 */
@Tag("UnitTest")
@DisplayName("Cedar Identity Policies Tests")
class CedarIdentityPoliciesTest {

  private static final Decision<AuthorizationUnit> ALLOWED =
      new Decision.Allowed<>(AuthorizationUnit.INSTANCE);
  private static final Decision<AuthorizationUnit> DENIED =
      new Decision.Denied<>(Decision.DenialReason.POLICY);
  private static final Decision<AuthorizationUnit> REAUTHENTICATION_REQUIRED =
      new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED);

  private final FakeProfileHouseholdShareRepository shares =
      new FakeProfileHouseholdShareRepository();
  private final FakeProfileRepository profiles = new FakeProfileRepository(shares);
  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository(shares);
  private final FakeProfileManagerRepository managers = new FakeProfileManagerRepository();
  private final FakeAuthSessionRepository sessions = new FakeAuthSessionRepository();
  private final FakeProfileManagerInvitationRepository managerInvitations =
      new FakeProfileManagerInvitationRepository();
  private final FakeDeviceRegistrationRepository registrations =
      new FakeDeviceRegistrationRepository();

  private final AuthorizationService authorizationService =
      new SecurityContextAuthorizationService(
          new CedarAuthorizationDecider(
              new BasicAuthorizationEngine(),
              new CedarPolicyBundle(
                  new BasicAuthorizationEngine(), new PathMatchingResourcePatternResolver()),
              new SliceAssembler(
                  List.of(
                      new LivePrincipalAuthorityContributor(accounts),
                      new SignedPrincipalContextContributor(),
                      new ContextHouseholdAccessContributor(accounts),
                      new SessionLivenessContributor(sessions),
                      new ProfileAvailabilityContributor(profiles),
                      new ProfileManagementContributor(profiles, managers, shares, accounts),
                      new AccountHouseholdContributor(accounts),
                      new LivePrincipalHouseholdContributor(accounts),
                      new PrincipalEligibilityContributor(accounts, profiles),
                      new ProfileSupervisionContributor(accounts, profiles, shares),
                      new ProfileDeletionContributor(accounts, managers, shares, Clock.systemUTC()),
                      new ShareFactsContributor(shares, profiles, managers, accounts),
                      new ManagerInvitationFactsContributor(managerInvitations),
                      new RegistrationFactsContributor(registrations, accounts))),
              new IntentPlanner(new ProfilePolicyPlanner(profiles)),
              ContributorStubs.systemClockFreshness(),
              new SimpleMeterRegistry()),
          accounts);

  private UserAccount account;
  private Profile personal;
  private AuthSession session;
  private UUID visitedHouseholdId;

  @BeforeEach
  void setUp() {
    account = accounts.save(AccountFixture.defaultAccountBuilder().build());
    personal =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .id(account.getPersonalProfileId())
                .householdId(account.getHouseholdId())
                .build());
    shares.save(
        activeShareBuilder()
            .profileId(personal.getId())
            .householdId(account.getHouseholdId())
            .structural(true)
            .build());
    session =
        sessions.save(
            AuthSession.builder()
                .accountId(account.getId())
                .contextHouseholdId(account.getHouseholdId())
                .selectedProfileId(personal.getId())
                .build());
    visitedHouseholdId = UUID.randomUUID();
  }

  @Nested
  @DisplayName("Profile picker and selection")
  class PickerAndSelection {

    @Test
    @DisplayName(
        "Should allow the membership picker and deny elsewhere when the context Household varies")
    void shouldAllowMembershipPickerAndDenyElsewhereWhenContextHouseholdVaries() {
      assertThat(decide(atHome(), new Intent.ViewProfilePicker())).isEqualTo(ALLOWED);
      assertThat(decide(visiting(), new Intent.ViewProfilePicker())).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow the picker when the visited Household share is active")
    void shouldAllowPickerWhenVisitedHouseholdShareIsActive() {
      shares.share(personal.getId(), visitedHouseholdId, false);

      assertThat(decide(visiting(), new Intent.ViewProfilePicker())).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should allow selection without a PIN when the Profile is available and unlocked")
    void shouldAllowSelectionWithoutPinWhenProfileIsAvailableAndUnlocked() {
      assertThat(decide(atHome(), new Intent.SelectProfile(personal.getId(), false)))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny selection when the Profile is unavailable in the context")
    void shouldDenySelectionWhenProfileIsUnavailableInContext() {
      var elsewhere = profiles.save(ProfileFixture.defaultProfileBuilder().build());

      assertThat(decide(atHome(), new Intent.SelectProfile(elsewhere.getId(), true)))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should lock an unpinned Adult when a Kid is available while keeping the Kid selectable")
    void shouldDenySelectionWhenSafetyRuleLocksProfile() {
      var kid =
          profiles.save(
              ProfileFixture.kidProfileBuilder().householdId(account.getHouseholdId()).build());
      shares.share(kid.getId(), account.getHouseholdId(), false);

      assertThat(decide(atHome(), new Intent.SelectProfile(personal.getId(), false)))
          .isEqualTo(DENIED);
      // The Kid causes the unpinned Adult lock; the Kid itself remains safe to select.
      assertThat(decide(atHome(), new Intent.SelectProfile(kid.getId(), false))).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should require the verified PIN when the Profile has one")
    void shouldRequireVerifiedPinWhenProfileHasOne() {
      personal.setPinHash("{argon2id}x");
      profiles.save(personal);

      assertThat(decide(atHome(), new Intent.SelectProfile(personal.getId(), false)))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.SelectProfile(personal.getId(), true)))
          .isEqualTo(ALLOWED);
    }
  }

  @Nested
  @DisplayName("Playback")
  class Playback {

    @Test
    @DisplayName("Should allow playback when every live fact holds")
    void shouldAllowPlaybackWhenEveryLiveFactHolds() {
      assertThat(decide(watching(personal.getId()), new Intent.Playback())).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny playback when the session is revoked")
    void shouldDenyPlaybackWhenSessionIsRevoked() {
      sessions.revoke(session.getId(), SessionRevocationReason.LOGOUT, Instant.now());

      assertThat(decide(watching(personal.getId()), new Intent.Playback())).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny playback when the live session no longer selects the Profile")
    void shouldDenyPlaybackWhenLiveSessionNoLongerSelectsProfile() {
      var identity = watching(personal.getId());
      session.setSelectedProfileId(null);
      sessions.save(session);

      assertThat(decide(identity, new Intent.Playback())).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny playback when the Account is disabled")
    void shouldDenyPlaybackWhenAccountIsDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(decide(watching(personal.getId()), new Intent.Playback())).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny playback when the selected Profile is no longer shared")
    void shouldDenyPlaybackWhenSelectedProfileIsNoLongerShared() {
      var managed =
          profiles.save(
              ProfileFixture.defaultProfileBuilder().householdId(account.getHouseholdId()).build());
      session.setSelectedProfileId(managed.getId());
      sessions.save(session);
      var identity = watching(managed.getId());
      var share = shares.share(managed.getId(), account.getHouseholdId(), false);

      assertThat(decide(identity, new Intent.Playback())).isEqualTo(ALLOWED);

      share.setStatus(ProfileShareStatus.ENDED);
      share.setEndedAt(Instant.now());
      shares.save(share);

      assertThat(decide(identity, new Intent.Playback())).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny playback when the Account may no longer use the context Household")
    void shouldDenyPlaybackWhenAccountMayNoLongerUseContextHousehold() {
      var identity =
          AuthenticatedIdentity.builder()
              .accountId(account.getId())
              .authSessionId(session.getId())
              .scope(TokenScope.PLAYBACK)
              .householdId(account.getHouseholdId())
              .householdRole(HouseholdRole.ADMIN)
              .contextHouseholdId(visitedHouseholdId)
              .profileId(personal.getId())
              .streamSessionId(UUID.randomUUID())
              .build();

      assertThat(decide(identity, new Intent.Playback())).isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Language preferences")
  class LanguagePreferences {

    @Test
    @DisplayName("Should allow language preferences when the Profile is the selected one")
    void shouldAllowLanguagePreferencesWhenTheProfileIsTheSelectedOne() {
      var identity =
          identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build();

      assertThat(decide(identity, new Intent.SetLanguagePreferences(personal.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny language preferences when the Profile is not the selected one")
    void shouldDenyLanguagePreferencesWhenTheProfileIsNotTheSelectedOne() {
      var other =
          profiles.save(
              ProfileFixture.defaultProfileBuilder().householdId(account.getHouseholdId()).build());
      shares.share(other.getId(), account.getHouseholdId(), false);
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(other.getId()).build());
      account.setServerAdmin(true);
      accounts.save(account);
      var identity =
          identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build();

      assertThat(decide(identity, new Intent.SetLanguagePreferences(other.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.SetLanguagePreferences(personal.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny language preferences when the selected Profile is no longer shared")
    void shouldDenyLanguagePreferencesWhenTheSelectedProfileIsNoLongerShared() {
      var shared =
          profiles.save(
              ProfileFixture.defaultProfileBuilder().householdId(account.getHouseholdId()).build());
      var share = shares.share(shared.getId(), account.getHouseholdId(), false);
      var identity = identityBuilder().scope(TokenScope.PROFILE).profileId(shared.getId()).build();

      share.setStatus(ProfileShareStatus.ENDED);
      share.setEndedAt(Instant.now());
      shares.save(share);

      assertThat(decide(identity, new Intent.SetLanguagePreferences(shared.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should deny language preferences when the Account may no longer use the context Household")
    void shouldDenyLanguagePreferencesWhenTheAccountMayNoLongerUseTheContextHousehold() {
      var identity =
          identityBuilder()
              .scope(TokenScope.PROFILE)
              .contextHouseholdId(visitedHouseholdId)
              .profileId(personal.getId())
              .build();

      assertThat(decide(identity, new Intent.SetLanguagePreferences(personal.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny language preferences when the Account is disabled")
    void shouldDenyLanguagePreferencesWhenTheAccountIsDisabled() {
      var identity =
          identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build();
      account.setEnabled(false);
      accounts.save(account);

      assertThat(decide(identity, new Intent.SetLanguagePreferences(personal.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny language preferences when the selected Profile is unknown")
    void shouldDenyLanguagePreferencesWhenTheSelectedProfileIsUnknown() {
      var missing = UUID.randomUUID();
      var identity = identityBuilder().scope(TokenScope.PROFILE).profileId(missing).build();

      assertThat(decide(identity, new Intent.SetLanguagePreferences(missing))).isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Reads")
  class Reads {

    @Test
    @DisplayName(
        "Should allow activity when the caller is the selected Profile, a manager, or a live"
            + " ServerAdmin")
    void shouldAllowActivityWhenCallerIsSelectedProfileManagerOrLiveServerAdmin() {
      var other = profiles.save(ProfileFixture.defaultProfileBuilder().build());

      assertThat(
              decide(watching(personal.getId()), new Intent.ViewProfileActivity(personal.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(watching(personal.getId()), new Intent.ViewProfileActivity(other.getId())))
          .isEqualTo(DENIED);
      // Self-management of the unrestricted Adult Personal Profile counts as management.
      assertThat(decide(atHome(), new Intent.ViewProfileActivity(personal.getId())))
          .isEqualTo(ALLOWED);

      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(other.getId()).build());
      assertThat(decide(atHome(), new Intent.ViewProfileActivity(other.getId())))
          .isEqualTo(ALLOWED);

      managers.deleteAll();
      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.ViewProfileActivity(other.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny activity when the Account that selected the Profile is disabled")
    void shouldDenyActivityWhenAccountThatSelectedProfileIsDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(
              decide(watching(personal.getId()), new Intent.ViewProfileActivity(personal.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny each administration read when the Account is disabled")
    void shouldDenyEachAdministrationReadWhenAccountIsDisabled() {
      var reads =
          List.<Intent.UnitIntent>of(
              new Intent.ViewHouseholdAdministration(account.getHouseholdId()),
              new Intent.ViewAccountAdministration(account.getId()),
              new Intent.ViewProfileAdministration(personal.getId()));
      assertThat(reads).allSatisfy(read -> assertThat(decide(atHome(), read)).isEqualTo(ALLOWED));

      account.setEnabled(false);
      accounts.save(account);

      assertThat(reads).allSatisfy(read -> assertThat(decide(atHome(), read)).isEqualTo(DENIED));
    }

    @Test
    @DisplayName(
        "Should allow only the selected Profile's activity when the session is on a Device")
    void shouldAllowOnlyTheSelectedProfilesActivityWhenTheSessionIsOnADevice() {
      var managed = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(managed.getId()).build());
      var device =
          onDevice(identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build());

      assertThat(decide(device, new Intent.ViewProfileActivity(personal.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(device, new Intent.ViewProfileActivity(managed.getId()))).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(device, new Intent.ViewProfileActivity(managed.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should deny every Profile's activity when a session on a Device has none selected")
    void shouldDenyEveryProfilesActivityWhenASessionOnADeviceHasNoneSelected() {
      assertThat(decide(onDevice(atHome()), new Intent.ViewProfileActivity(personal.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should fail closed when the activity Profile is unknown")
    void shouldFailClosedWhenActivityProfileIsUnknown() {
      assertThat(decide(atHome(), new Intent.ViewProfileActivity(UUID.randomUUID())))
          .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    }

    @Test
    @DisplayName("Should fail closed when the selected Profile was deleted")
    void shouldFailClosedWhenSelectedProfileWasDeleted() {
      var staleIdentity =
          identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build();
      profiles.deleteById(personal.getId());

      assertThat(decide(staleIdentity, new Intent.ViewProfileActivity(personal.getId())))
          .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    }

    @Test
    @DisplayName(
        "Should allow Household administration when the caller is its HouseholdAdmin or ServerAdmin")
    void shouldAllowHouseholdAdministrationWhenCallerIsHouseholdAdminOrServerAdmin() {
      assertThat(decide(atHome(), new Intent.ViewHouseholdAdministration(account.getHouseholdId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.ViewHouseholdAdministration(visitedHouseholdId)))
          .isEqualTo(DENIED);
      assertThat(decide(member(), new Intent.ViewHouseholdAdministration(account.getHouseholdId())))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(member(), new Intent.ViewHouseholdAdministration(visitedHouseholdId)))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should allow Account administration when the caller is a HouseholdAdmin or ServerAdmin")
    void shouldAllowAccountAdministrationWhenCallerIsHouseholdAdminOrServerAdmin() {
      var neighbour =
          accounts.save(
              AccountFixture.defaultAccountBuilder().householdId(account.getHouseholdId()).build());
      var stranger = accounts.save(AccountFixture.defaultAccountBuilder().build());

      assertThat(decide(atHome(), new Intent.ViewAccountAdministration(neighbour.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.ViewAccountAdministration(stranger.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.ViewAccountAdministration(UUID.randomUUID())))
          .isEqualTo(DENIED);
      assertThat(decide(member(), new Intent.ViewAccountAdministration(neighbour.getId())))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(member(), new Intent.ViewAccountAdministration(stranger.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should allow own Account administration when the caller is a HouseholdAdmin")
    void shouldAllowOwnAccountAdministrationWhenCallerIsHouseholdAdmin() {
      assertThat(decide(atHome(), new Intent.ViewAccountAdministration(account.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should deny own Account administration when signed and live Household facts conflict")
    void shouldDenyOwnAccountAdministrationWhenSignedAndLiveHouseholdFactsConflict() {
      var staleIdentity = atHome();
      account.setHouseholdId(visitedHouseholdId);
      accounts.save(account);

      assertThat(decide(staleIdentity, new Intent.ViewAccountAdministration(account.getId())))
          .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    }

    @Test
    @DisplayName(
        "Should allow Profile administration when the caller is a manager, hosting admin, or"
            + " ServerAdmin")
    void shouldAllowProfileAdministrationWhenCallerIsManagerHostingAdminOrServerAdmin() {
      var visitingProfile = profiles.save(ProfileFixture.defaultProfileBuilder().build());

      assertThat(decide(atHome(), new Intent.ViewProfileAdministration(visitingProfile.getId())))
          .isEqualTo(DENIED);
      shares.share(visitingProfile.getId(), account.getHouseholdId(), false);
      assertThat(decide(atHome(), new Intent.ViewProfileAdministration(visitingProfile.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(member(), new Intent.ViewProfileAdministration(visitingProfile.getId())))
          .isEqualTo(DENIED);

      managers.save(
          ProfileManager.builder()
              .accountId(account.getId())
              .profileId(visitingProfile.getId())
              .build());
      assertThat(decide(member(), new Intent.ViewProfileAdministration(visitingProfile.getId())))
          .isEqualTo(ALLOWED);
      managers.deleteAll();

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(member(), new Intent.ViewProfileAdministration(visitingProfile.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should not treat a restricted Personal Profile as self-managed when evaluating"
            + " administration")
    void shouldNotTreatRestrictedPersonalProfileAsSelfManagedWhenEvaluatingAdministration() {
      personal.setMaximumAllowedRatingAge(12);
      profiles.save(personal);

      assertThat(decide(member(), new Intent.ViewProfileAdministration(personal.getId())))
          .isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Administration")
  class Administration {

    @Test
    @DisplayName(
        "Should allow ServerAdmin authority changes when the caller is fresh, live, and enabled")
    void shouldAllowServerAdminAuthorityChangesWhenCallerFreshLiveEnabledAdmin() {
      account.setServerAdmin(true);
      accounts.save(account);
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());
      var fresh = withReauthenticatedAt(atHome(), Instant.now());

      assertThat(decide(fresh, new Intent.GrantServerAdmin(target.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(fresh, new Intent.RevokeServerAdmin(target.getId()))).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should require reauthentication when all other authorization requirements are met")
    void shouldRequireReauthenticationWhenOnlyCeremonyIsMissing() {
      account.setServerAdmin(true);
      accounts.save(account);
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());

      assertThat(decide(atHome(), new Intent.GrantServerAdmin(target.getId())))
          .isEqualTo(REAUTHENTICATION_REQUIRED);
    }

    @Test
    @DisplayName("Should report not fresh when the reauthentication claim is stale or future-dated")
    void shouldReportNotFreshWhenCeremonyClaimStaleOrFutureDated() {
      account.setServerAdmin(true);
      accounts.save(account);
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());
      var stale = withReauthenticatedAt(atHome(), Instant.now().minus(Duration.ofHours(1)));
      var future = withReauthenticatedAt(atHome(), Instant.now().plus(Duration.ofHours(1)));

      assertThat(decide(stale, new Intent.GrantServerAdmin(target.getId())))
          .isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(future, new Intent.GrantServerAdmin(target.getId())))
          .isEqualTo(REAUTHENTICATION_REQUIRED);
    }

    @Test
    @DisplayName("Should keep a policy denial when authority is missing")
    void shouldKeepPolicyDenialWhenAuthorityMissing() {
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());
      var fresh = withReauthenticatedAt(atHome(), Instant.now());

      assertThat(decide(atHome(), new Intent.GrantServerAdmin(target.getId()))).isEqualTo(DENIED);
      assertThat(decide(fresh, new Intent.GrantServerAdmin(target.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should keep the policy denial when the admin Account is disabled")
    void shouldKeepPolicyDenialWhenAdminAccountIsDisabled() {
      account.setServerAdmin(true);
      account.setEnabled(false);
      accounts.save(account);
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());

      assertThat(decide(atHome(), new Intent.GrantServerAdmin(target.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should allow Account administration writes only when the caller is live ServerAdmin")
    void shouldAllowAccountAdministrationWritesOnlyWhenCallerLiveServerAdmin() {
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());

      assertThat(decide(atHome(), new Intent.GrantHouseholdAdmin(target.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.RevokeHouseholdAdmin(target.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.DisableAccount(target.getId()))).isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.EnableAccount(target.getId()))).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.GrantHouseholdAdmin(target.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.RevokeHouseholdAdmin(target.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.DisableAccount(target.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.EnableAccount(target.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.CreateHousehold())).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny Household creation when the caller is not live ServerAdmin")
    void shouldDenyHouseholdCreationWhenCallerNotLiveServerAdmin() {
      assertThat(decide(atHome(), new Intent.CreateHousehold())).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow the Household catalogue only when the caller is live ServerAdmin")
    void shouldAllowHouseholdCatalogueOnlyWhenCallerLiveServerAdmin() {
      assertThat(decide(atHome(), new Intent.ViewHouseholds())).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.ViewHouseholds())).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should allow Household rename when the caller is its live HouseholdAdmin or ServerAdmin")
    void shouldAllowHouseholdRenameWhenCallerLiveHouseholdAdminOrServerAdmin() {
      var home = account.getHouseholdId();

      assertThat(decide(atHome(), new Intent.RenameHousehold(home))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.RenameHousehold(visitedHouseholdId)))
          .isEqualTo(DENIED);

      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.RenameHousehold(home))).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.RenameHousehold(visitedHouseholdId)))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should allow Account rename when the caller is itself or ServerAdmin")
    void shouldAllowAccountRenameWhenCallerSelfOrServerAdmin() {
      var target = accounts.save(AccountFixture.defaultAccountBuilder().build());

      assertThat(decide(member(), new Intent.RenameAccount(account.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(member(), new Intent.RenameAccount(target.getId()))).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(member(), new Intent.RenameAccount(target.getId()))).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny self rename when the Account is disabled")
    void shouldDenySelfRenameWhenAccountDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(decide(member(), new Intent.RenameAccount(account.getId()))).isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Profile management")
  class ProfileManagement {

    @Test
    @DisplayName(
        "Should allow Profile creation when the caller is an eligible local admin or ServerAdmin")
    void shouldAllowProfileCreationWhenCallerIsEligibleLocalAdminOrServerAdmin() {
      assertThat(decide(atHome(), new Intent.CreateProfile(account.getHouseholdId())))
          .isEqualTo(ALLOWED);
      assertThat(
              decide(atHome(), new Intent.CreateProfileWithLocalManager(account.getHouseholdId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.CreateProfile(visitedHouseholdId))).isEqualTo(DENIED);

      // The live row decides the role, not the token claim.
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.CreateProfile(account.getHouseholdId())))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.CreateProfile(visitedHouseholdId))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.CreateProfileWithLocalManager(visitedHouseholdId)))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should refuse Profile creation when the admin's own Profile is restricted")
    void shouldRefuseProfileCreationWhenAdminOwnProfileIsRestricted() {
      personal.setMaximumAllowedRatingAge(12);
      profiles.save(personal);

      assertThat(decide(atHome(), new Intent.CreateProfile(account.getHouseholdId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should restrict Profile edits when the caller is a manager or share-derived supervisor")
    void shouldRestrictProfileEditsWhenCallerIsManagerOrSupervisor() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      shares.save(
          activeShareBuilder()
              .profileId(kid.getId())
              .householdId(account.getHouseholdId())
              .build());

      // Supervising HouseholdAdmin (restricted Profile shared into their Household).
      assertThat(decide(atHome(), new Intent.RenameProfile(kid.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.ManageProfilePin(kid.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.ChangeProfileKind(kid.getId(), ProfileKind.ADULT)))
          .isEqualTo(DENIED);

      // A live MEMBER of the hosting Household supervises nothing.
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(member(), new Intent.RenameProfile(kid.getId()))).isEqualTo(DENIED);

      // A direct manager changes kind (ceilinged: the target stays restricted).
      kid.setMaximumAllowedRatingAge(12);
      profiles.save(kid);
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(kid.getId()).build());
      assertThat(decide(member(), new Intent.ChangeProfileKind(kid.getId(), ProfileKind.ADULT)))
          .isEqualTo(
              new Decision.Allowed<>(
                  new ProfilePolicyTransition(
                      ProfileKind.ADULT, 12, ProfilePolicyTransition.Classification.KIND_CHANGE)));
    }

    @Test
    @DisplayName("Should deny ordinary PIN management when ServerAdmin has no Profile relationship")
    void shouldDenyOrdinaryPinManagementWhenServerAdminHasNoProfileRelationship() {
      var unrelated = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(decide(atHome(), new Intent.ManageProfilePin(unrelated.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should allow a Profile's language preferences when the caller manages it, selected or not")
    void shouldAllowProfileLanguagePreferencesWhenCallerManagesProfile() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      var change = new Intent.SetProfileLanguagePreferences(kid.getId());
      var watchingAsPersonal =
          identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build();

      // The sovereign Account manages its own Personal Profile.
      assertThat(decide(atHome(), new Intent.SetProfileLanguagePreferences(personal.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), change)).isEqualTo(DENIED);

      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(kid.getId()).build());
      assertThat(decide(atHome(), change)).isEqualTo(ALLOWED);
      assertThat(decide(watchingAsPersonal, change)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should deny a Profile's language preferences when the caller does not manage the Profile")
    void shouldDenyProfileLanguagePreferencesWhenCallerDoesNotManageProfile() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      shares.share(kid.getId(), account.getHouseholdId(), false);
      var change = new Intent.SetProfileLanguagePreferences(kid.getId());
      var watchingAsKid =
          identityBuilder().scope(TokenScope.PROFILE).profileId(kid.getId()).build();

      // Supervision edits the name, never the preferences.
      assertThat(decide(atHome(), new Intent.RenameProfile(kid.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), change)).isEqualTo(DENIED);
      // A session that has it selected changes them as the viewer, not as a manager.
      assertThat(decide(watchingAsKid, new Intent.SetLanguagePreferences(kid.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(watchingAsKid, change)).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), change)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should deny a Profile's language preferences when the managing Account is disabled")
    void shouldDenyProfileLanguagePreferencesWhenManagingAccountIsDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(decide(atHome(), new Intent.SetProfileLanguagePreferences(personal.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should require fresh reauthentication when lifting the final restriction")
    void shouldRequireFreshReauthenticationWhenLiftingFinalRestriction() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(kid.getId()).build());
      var lift = new Intent.ChangeProfileKind(kid.getId(), ProfileKind.ADULT);

      assertThat(decide(atHome(), lift))
          .isEqualTo(new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED));
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), lift))
          .isEqualTo(
              new Decision.Allowed<>(
                  new ProfilePolicyTransition(
                      ProfileKind.ADULT,
                      null,
                      ProfilePolicyTransition.Classification.LIFT_FINAL_RESTRICTION)));
    }

    @Test
    @DisplayName(
        "Should allow restricting a sovereign Adult when the caller is a fresh ServerAdmin")
    void shouldAllowRestrictingSovereignAdultWhenCallerIsFreshServerAdmin() {
      var sovereign = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      profiles.linkTo(sovereign.getId(), UUID.randomUUID());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(sovereign.getId()).build());
      var restrict = new Intent.SetProfileContentCeiling(sovereign.getId(), 12);

      // Even a fresh direct manager cannot restrict a sovereign Adult.
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), restrict))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), restrict))
          .isEqualTo(new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED));
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), restrict))
          .isEqualTo(
              new Decision.Allowed<>(
                  new ProfilePolicyTransition(
                      ProfileKind.ADULT,
                      12,
                      ProfilePolicyTransition.Classification.RESTRICT_SOVEREIGN_ADULT)));
    }

    @Test
    @DisplayName("Should return the normalized transition when the policy change is allowed")
    void shouldReturnNormalizedTransitionWhenPolicyChangeIsAllowed() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(kid.getId()).build());

      var decision = decide(atHome(), new Intent.SetProfileContentCeiling(kid.getId(), 12));

      assertThat(decision)
          .isEqualTo(
              new Decision.Allowed<>(
                  new ProfilePolicyTransition(
                      ProfileKind.KID, 12, ProfilePolicyTransition.Classification.ORDINARY_EDIT)));
    }

    @Test
    @DisplayName("Should allow the administrative PIN reset when the caller is a fresh ServerAdmin")
    void shouldAllowAdministrativePinResetWhenCallerIsFreshServerAdmin() {
      var reset = new Intent.AdministrativelyResetProfilePin(personal.getId());

      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), reset)).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), reset)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), reset)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should allow ordinary deletion when the caller is the fresh sole manager")
    void shouldAllowOrdinaryDeletionWhenCallerIsFreshSoleManager() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      var delete = new Intent.DeleteProfile(orphan.getId());
      var fresh = withReauthenticatedAt(atHome(), Instant.now());

      assertThat(decide(atHome(), delete)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(fresh, delete)).isEqualTo(ALLOWED);

      // A live share keeps the Profile undeletable.
      var share = shares.share(orphan.getId(), visitedHouseholdId, false);
      assertThat(decide(fresh, delete)).isEqualTo(DENIED);
      shares.deleteById(share.getId());

      // A co-manager keeps a veto until they relinquish.
      managers.save(
          ProfileManager.builder().accountId(UUID.randomUUID()).profileId(orphan.getId()).build());
      assertThat(decide(fresh, delete)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should refuse supervision when the admin's own Profile is restricted")
    void shouldRefuseSupervisionWhenAdminOwnProfileIsRestricted() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      shares.share(kid.getId(), account.getHouseholdId(), false);
      personal.setMaximumAllowedRatingAge(12);
      profiles.save(personal);

      assertThat(decide(atHome(), new Intent.RenameProfile(kid.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should fail closed when a policy change targets a Profile that does not exist")
    void shouldFailClosedWhenPolicyChangeTargetsMissingProfile() {
      assertThat(
              decide(
                  withReauthenticatedAt(atHome(), Instant.now()),
                  new Intent.ChangeProfileKind(UUID.randomUUID(), ProfileKind.ADULT)))
          .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    }

    @Test
    @DisplayName("Should refuse deletion when a linked Personal Profile is targeted standalone")
    void shouldRefuseDeletionWhenLinkedPersonalProfileIsTargetedStandalone() {
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(personal.getId()).build());
      // The personal Profile is linked (some Account's personalProfileId points at it).
      var owner = accounts.save(AccountFixture.defaultAccountBuilder().build());
      owner.setPersonalProfileId(personal.getId());
      accounts.save(owner);

      assertThat(
              decide(
                  withReauthenticatedAt(atHome(), Instant.now()),
                  new Intent.DeleteProfile(personal.getId())))
          .isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Sharing")
  class Sharing {

    @Test
    @DisplayName(
        "Should authorize a share request when the caller has manager or sovereign authority")
    void shouldAuthorizeShareRequestWhenCallerHasManagerOrSovereignAuthority() {
      // The principal's own unrestricted Adult Personal Profile: its own Account may request its
      // share.
      assertThat(decide(atHome(), new Intent.RequestProfileShare(personal.getId())))
          .isEqualTo(ALLOWED);

      // A retained direct manager of someone ELSE's sovereign Personal Profile cannot request its
      // share.
      var other = accounts.save(AccountFixture.defaultAccountBuilder().build());
      var otherPersonal =
          profiles.save(
              ProfileFixture.defaultProfileBuilder().id(other.getPersonalProfileId()).build());
      managers.save(
          ProfileManager.builder()
              .accountId(account.getId())
              .profileId(otherPersonal.getId())
              .build());
      assertThat(decide(atHome(), new Intent.RequestProfileShare(otherPersonal.getId())))
          .isEqualTo(DENIED);

      // Any direct manager may request the share of an unlinked Profile — and, apart from
      // ServerAdmin, nobody else.
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      assertThat(decide(atHome(), new Intent.RequestProfileShare(orphan.getId())))
          .isEqualTo(DENIED);
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), new Intent.RequestProfileShare(orphan.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should show a Profile's shares when the caller manages it or is ServerAdmin")
    void shouldShowProfileSharesWhenCallerManagesItOrIsServerAdmin() {
      assertThat(decide(atHome(), new Intent.ViewProfileShares(personal.getId())))
          .isEqualTo(ALLOWED);

      // Hosting a Profile does not tell a HouseholdAdmin where else its share is requested.
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var view = new Intent.ViewProfileShares(orphan.getId());
      shares.share(orphan.getId(), account.getHouseholdId(), false);
      assertThat(decide(atHome(), view)).isEqualTo(DENIED);

      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), view)).isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), view)).isEqualTo(DENIED);
      managers.deleteAll();

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), view)).isEqualTo(ALLOWED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(atHome(), view)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should not show a Profile's shares when the caller's own Personal Profile is"
            + " supervised")
    void shouldNotShowProfileSharesWhenCallersOwnPersonalProfileIsSupervised() {
      var view = new Intent.ViewProfileShares(personal.getId());
      assertThat(decide(member(), view)).isEqualTo(ALLOWED);

      // A supervised person is not a ProfileManager of their own Profile (ADR 0024).
      personal.setMaximumAllowedRatingAge(12);
      profiles.save(personal);
      assertThat(decide(member(), view)).isEqualTo(DENIED);

      personal.setMaximumAllowedRatingAge(null);
      personal.setKind(ProfileKind.KID);
      profiles.save(personal);
      assertThat(decide(member(), view)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should let a principal view a Household's share history only when it is a live"
            + " ServerAdmin")
    void shouldLetPrincipalViewHouseholdsShareHistoryOnlyWhenItIsLiveServerAdmin() {
      var home = new Intent.ViewHouseholdShareHistory(account.getHouseholdId());
      var elsewhere = new Intent.ViewHouseholdShareHistory(visitedHouseholdId);

      // Administering the Household is not enough.
      assertThat(decide(atHome(), home)).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), home)).isEqualTo(ALLOWED);
      assertThat(decide(member(), elsewhere)).isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), home)).isEqualTo(DENIED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(atHome(), home)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should let an enabled Account follow share changes when its session is not device-bound")
    void shouldLetAnEnabledAccountFollowShareChangesWhenItsSessionIsNotDeviceBound() {
      var follow = new Intent.ViewProfileShareChanges();

      assertThat(decide(atHome(), follow)).isEqualTo(ALLOWED);
      assertThat(decide(member(), follow)).isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), follow)).isEqualTo(DENIED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(atHome(), follow)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny sovereign share ending when the Personal Profile is restricted")
    void shouldDenySovereignShareEndingWhenPersonalProfileIsRestricted() {
      var visit =
          shares.save(
              activeShareBuilder()
                  .profileId(personal.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      personal.setMaximumAllowedRatingAge(12);
      profiles.save(personal);
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);

      // A supervised person no longer ends their own Profile's visits.
      assertThat(decide(member(), new Intent.EndProfileShare(visit.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should allow a pending share request decision when the caller is target admin or"
            + " ServerAdmin")
    void shouldAllowPendingShareRequestDecisionWhenCallerIsTargetAdminOrServerAdmin() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var shareRequest =
          shares.save(
              pendingShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(account.getHouseholdId())
                  .build());

      assertThat(decide(atHome(), new Intent.AcceptProfileShare(shareRequest.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.DeclineProfileShare(shareRequest.getId())))
          .isEqualTo(ALLOWED);

      // A live MEMBER of the target cannot; the token's ADMIN claim never decides.
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.AcceptProfileShare(shareRequest.getId())))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.AcceptProfileShare(shareRequest.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should refuse deciding a share when it does not exist")
    void shouldRefuseDecidingShareWhenItDoesNotExist() {
      assertThat(decide(atHome(), new Intent.AcceptProfileShare(UUID.randomUUID())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should allow the sovereign Account to cancel a pending share request of its own Personal"
            + " Profile")
    void shouldAllowSovereignAccountToCancelPendingShareRequestOfOwnPersonalProfile() {
      var formerManager = accounts.save(AccountFixture.defaultAccountBuilder().build());
      var shareRequest =
          shares.save(
              pendingShareBuilder()
                  .profileId(personal.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      shareRequest.setRequestedByAccountId(formerManager.getId());
      shares.save(shareRequest);

      assertThat(decide(atHome(), new Intent.CancelProfileShare(shareRequest.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should allow the requester and deny a stranger when a pending share request is canceled")
    void shouldAllowRequesterAndDenyStrangerWhenPendingShareRequestIsCanceled() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var shareRequest =
          shares.save(
              pendingShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      shareRequest.setRequestedByAccountId(account.getId());
      shares.save(shareRequest);

      assertThat(decide(atHome(), new Intent.CancelProfileShare(shareRequest.getId())))
          .isEqualTo(ALLOWED);

      var strangersShareRequest =
          shares.save(
              pendingShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(UUID.randomUUID())
                  .build());
      var stranger = accounts.save(AccountFixture.defaultAccountBuilder().build());
      strangersShareRequest.setRequestedByAccountId(stranger.getId());
      shares.save(strangersShareRequest);
      assertThat(decide(atHome(), new Intent.CancelProfileShare(strangersShareRequest.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should authorize an active share end when the caller occupies an ADR-listed seat")
    void shouldAuthorizeActiveShareEndWhenCallerOccupiesAdrListedSeat() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var hosted =
          shares.save(
              activeShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(account.getHouseholdId())
                  .build());

      // Target Household's live admin.
      assertThat(decide(atHome(), new Intent.EndProfileShare(hosted.getId()))).isEqualTo(ALLOWED);

      // A direct manager may end a local share, but not one into another Household.
      var elsewhere =
          shares.save(
              activeShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.EndProfileShare(elsewhere.getId()))).isEqualTo(DENIED);
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), new Intent.EndProfileShare(elsewhere.getId()))).isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.EndProfileShare(hosted.getId()))).isEqualTo(ALLOWED);

      // The sovereign Account over its own Personal Profile's visits.
      var visit =
          shares.save(
              activeShareBuilder()
                  .profileId(personal.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      assertThat(decide(atHome(), new Intent.EndProfileShare(visit.getId()))).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny ordinary share termination by an unrelated ServerAdmin")
    void shouldDenyOrdinaryShareTerminationByUnrelatedServerAdmin() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var hosted =
          shares.save(
              activeShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(decide(atHome(), new Intent.EndProfileShare(hosted.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow the administrative end only when the caller is a fresh ServerAdmin")
    void shouldAllowAdministrativelyEndOnlyWhenCallerIsFreshServerAdmin() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var hosted =
          shares.save(
              activeShareBuilder()
                  .profileId(orphan.getId())
                  .householdId(visitedHouseholdId)
                  .build());
      var administrativelyEnd = new Intent.AdministrativelyEndProfileShare(hosted.getId());

      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), administrativelyEnd))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), administrativelyEnd)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), administrativelyEnd))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny ordinary and administrative end when the share is structural")
    void shouldDenyOrdinaryAndAdministrativelyEndWhenShareIsStructural() {
      var structural =
          shares
              .findByProfileIdAndHouseholdIdAndStatus(
                  personal.getId(), account.getHouseholdId(), ProfileShareStatus.ACTIVE)
              .orElseThrow();

      assertThat(decide(atHome(), new Intent.EndProfileShare(structural.getId())))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(
              decide(
                  withReauthenticatedAt(atHome(), Instant.now()),
                  new Intent.AdministrativelyEndProfileShare(structural.getId())))
          .isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Share codes")
  class ShareCodes {

    @Test
    @DisplayName(
        "Should allow share code administration when the caller is the Household's live admin or"
            + " ServerAdmin")
    void shouldAllowShareCodeAdministrationWhenCallerIsHouseholdsLiveAdminOrServerAdmin() {
      var home = account.getHouseholdId();

      assertThat(administration(home)).allSatisfy(intent -> assertDecision(intent, ALLOWED));
      assertThat(administration(visitedHouseholdId))
          .allSatisfy(intent -> assertDecision(intent, DENIED));

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(administration(visitedHouseholdId))
          .allSatisfy(intent -> assertDecision(intent, ALLOWED));
    }

    @Test
    @DisplayName("Should deny share code administration when the live role is no longer admin")
    void shouldDenyShareCodeAdministrationWhenLiveRoleIsNoLongerAdmin() {
      var home = account.getHouseholdId();
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);

      // The session still carries the admin role it was signed with.
      assertThat(atHome().householdRole()).isEqualTo(HouseholdRole.ADMIN);
      assertThat(administration(home)).allSatisfy(intent -> assertDecision(intent, DENIED));
    }

    @Test
    @DisplayName(
        "Should deny share code administration when the session is device-bound or the Account is"
            + " disabled")
    void shouldDenyShareCodeAdministrationWhenSessionIsDeviceBoundOrAccountIsDisabled() {
      var home = account.getHouseholdId();
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(administration(home))
          .allSatisfy(intent -> assertThat(decide(onDevice(atHome()), intent)).isEqualTo(DENIED));

      account.setEnabled(false);
      accounts.save(account);
      assertThat(administration(home)).allSatisfy(intent -> assertDecision(intent, DENIED));
    }

    @Test
    @DisplayName(
        "Should let an enabled Account look a share code up when its session is not device-bound")
    void shouldLetEnabledAccountLookShareCodeUpWhenItsSessionIsNotDeviceBound() {
      var lookUp = new Intent.ViewShareCodeHousehold();
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);

      assertThat(decide(member(), lookUp)).isEqualTo(ALLOWED);
      assertThat(decide(onDevice(member()), lookUp)).isEqualTo(DENIED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(member(), lookUp)).isEqualTo(DENIED);
    }

    private List<Intent.UnitIntent> administration(UUID householdId) {
      return List.of(
          new Intent.IssueShareCode(householdId),
          new Intent.ViewShareCodes(householdId),
          new Intent.WithdrawShareCode(householdId));
    }

    private void assertDecision(Intent.UnitIntent intent, Decision<AuthorizationUnit> expected) {
      assertThat(decide(atHome(), intent)).as("%s", intent).isEqualTo(expected);
    }
  }

  private ProfileHouseholdShare.ProfileHouseholdShareBuilder<?, ?> pendingShareBuilder() {
    return ProfileHouseholdShare.builder().status(ProfileShareStatus.PENDING);
  }

  @Nested
  @DisplayName("Direct ProfileManagers")
  class Managers {

    @Test
    @DisplayName("Should allow a manager invitation only when the caller has durable management")
    void shouldAllowManagerInvitationOnlyWhenCallerHasDurableManagement() {
      assertThat(decide(atHome(), new Intent.InviteProfileManager(personal.getId())))
          .isEqualTo(ALLOWED);

      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      assertThat(decide(atHome(), new Intent.InviteProfileManager(orphan.getId())))
          .isEqualTo(DENIED);

      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), new Intent.InviteProfileManager(orphan.getId())))
          .isEqualTo(ALLOWED);

      // A supervising HouseholdAdmin proposes while the restricted Profile is hosted with them.
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      assertThat(decide(atHome(), new Intent.InviteProfileManager(kid.getId()))).isEqualTo(DENIED);
      shares.share(kid.getId(), account.getHouseholdId(), false);
      assertThat(decide(atHome(), new Intent.InviteProfileManager(kid.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow invitation visibility when the caller is a manager or ServerAdmin")
    void shouldAllowInvitationVisibilityWhenCallerIsManagerOrServerAdmin() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var view = new Intent.ViewManagerInvitations(orphan.getId());
      assertThat(decide(atHome(), view)).isEqualTo(DENIED);

      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), view)).isEqualTo(ALLOWED);
      managers.deleteAll();

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), view)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should refuse who manages a Profile when a HouseholdAdmin only supervises it")
    void shouldRefuseWhoManagesAProfileWhenAHouseholdAdminOnlySupervisesIt() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      shares.share(kid.getId(), account.getHouseholdId(), false);

      assertThat(decide(atHome(), new Intent.ViewProfileManagers(kid.getId())))
          .as("supervising HouseholdAdmin")
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should let a manager see who manages a Profile only when the session is not device-bound")
    void shouldLetAManagerSeeWhoManagesAProfileOnlyWhenTheSessionIsNotDeviceBound() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      var view = new Intent.ViewProfileManagers(kid.getId());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(kid.getId()).build());

      assertThat(decide(atHome(), view)).as("manager at home").isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), view)).as("manager on a device").isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should let a ServerAdmin see who manages a Profile only when the session is not"
            + " device-bound and the Account is enabled")
    void
        shouldLetAServerAdminSeeWhoManagesAProfileOnlyWhenTheSessionIsNotDeviceBoundAndTheAccountIsEnabled() {
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      var view = new Intent.ViewProfileManagers(kid.getId());
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(decide(atHome(), view)).as("ServerAdmin at home").isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), view)).as("ServerAdmin on a device").isEqualTo(DENIED);
      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(atHome(), view)).as("disabled ServerAdmin").isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should let an enabled Account read the invitations it received only when its session is"
            + " not device-bound")
    void shouldLetAnEnabledAccountReadTheInvitationsItReceivedOnlyWhenItsSessionIsNotDeviceBound() {
      var received = new Intent.ViewReceivedManagerInvitations();
      assertThat(decide(atHome(), received)).isEqualTo(ALLOWED);
      assertThat(decide(member(), received)).isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), received)).isEqualTo(DENIED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(atHome(), received)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should let only the named Account read an invitation when its session is not device-bound")
    void shouldLetOnlyTheNamedAccountReadAnInvitationWhenItsSessionIsNotDeviceBound() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var invitation =
          new Intent.ViewReceivedManagerInvitation(
              pendingManagerInvitation(orphan.getId(), account.getId()).getId());
      assertThat(decide(atHome(), invitation)).isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), invitation)).isEqualTo(DENIED);

      // The inviter and a ServerAdmin read it through the Profile's administration instead.
      var someoneElses = pendingManagerInvitation(orphan.getId(), UUID.randomUUID());
      someoneElses.setInviterAccountId(account.getId());
      managerInvitations.save(someoneElses);
      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.ViewReceivedManagerInvitation(someoneElses.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.ViewReceivedManagerInvitation(UUID.randomUUID())))
          .isEqualTo(DENIED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(atHome(), invitation)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow an invitation answer when the caller is the named recipient")
    void shouldAllowInvitationAnswerWhenCallerIsNamedRecipient() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var invitation = pendingManagerInvitation(orphan.getId(), account.getId());

      assertThat(decide(atHome(), new Intent.AcceptManagerInvitation(invitation.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.DeclineManagerInvitation(invitation.getId())))
          .isEqualTo(ALLOWED);

      // Consent is the recipient's alone: even ServerAdmin cannot answer for them.
      var someoneElse = pendingManagerInvitation(orphan.getId(), UUID.randomUUID());
      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.AcceptManagerInvitation(someoneElse.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.DeclineManagerInvitation(someoneElse.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.AcceptManagerInvitation(UUID.randomUUID())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should allow invitation cancellation when the caller is the inviter or ServerAdmin")
    void shouldAllowInvitationCancellationWhenCallerIsInviterOrServerAdmin() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var strangers = pendingManagerInvitation(orphan.getId(), UUID.randomUUID());
      assertThat(decide(atHome(), new Intent.CancelManagerInvitation(strangers.getId())))
          .isEqualTo(DENIED);

      var mine = pendingManagerInvitation(orphan.getId(), UUID.randomUUID());
      mine.setInviterAccountId(account.getId());
      managerInvitations.save(mine);
      assertThat(decide(atHome(), new Intent.CancelManagerInvitation(mine.getId())))
          .isEqualTo(ALLOWED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.CancelManagerInvitation(strangers.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should allow relinquishment when the caller has a stored grant")
    void shouldAllowRelinquishmentWhenCallerHasStoredGrant() {
      // The sovereign self-manages without a row: nothing to relinquish.
      assertThat(decide(atHome(), new Intent.RelinquishProfileManagement(personal.getId())))
          .isEqualTo(DENIED);

      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), new Intent.RelinquishProfileManagement(orphan.getId())))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should allow manager removal when the caller is the sovereign Account")
    void shouldAllowManagerRemovalWhenCallerIsSovereignAccount() {
      assertThat(decide(atHome(), new Intent.RemoveProfileManager(personal.getId())))
          .isEqualTo(ALLOWED);

      // A direct manager of someone else's Profile is a peer, and peers cannot remove peers.
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      managers.save(
          ProfileManager.builder().accountId(account.getId()).profileId(orphan.getId()).build());
      assertThat(decide(atHome(), new Intent.RemoveProfileManager(orphan.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should require a fresh ServerAdmin when a manager is administratively granted")
    void shouldRequireFreshServerAdminWhenManagerIsAdministrativelyGranted() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var grant = new Intent.AdministrativelyGrantProfileManager(orphan.getId());

      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), grant)).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), grant)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), grant)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should require a fresh ServerAdmin when a manager is administratively removed")
    void shouldRequireFreshServerAdminWhenManagerIsAdministrativelyRemoved() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var removal = new Intent.AdministrativelyRemoveProfileManager(orphan.getId());

      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), removal)).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), removal)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), removal))
          .isEqualTo(ALLOWED);
    }
  }

  private ProfileManagerInvitation pendingManagerInvitation(UUID profileId, UUID recipientId) {
    return managerInvitations.save(
        ProfileManagerInvitation.builder()
            .profileId(profileId)
            .profileName("Joe")
            .inviterAccountId(UUID.randomUUID())
            .inviterDisplayName("Inviter")
            .recipientAccountId(recipientId)
            .recipientEmail("recipient@example.com")
            .expiresAt(Instant.now().plusSeconds(3600))
            .publicId(UUID.randomUUID().toString())
            .secretDigest(new byte[] {1})
            .build());
  }

  @Nested
  @DisplayName("Devices")
  class Devices {

    @Test
    @DisplayName("Should forbid administration when the session is device-bound")
    void shouldForbidAdministrationWhenSessionDeviceBound() {
      account.setServerAdmin(true);
      accounts.save(account);
      var device = onDevice(withReauthenticatedAt(atHome(), Instant.now()));

      // Otherwise-allowed seats: the forbid alone flips each one.
      assertThat(decide(device, new Intent.AddLibrary())).isEqualTo(DENIED);
      assertThat(decide(device, new Intent.RenameAccount(account.getId()))).isEqualTo(DENIED);
      assertThat(decide(device, new Intent.ViewHouseholdAdministration(account.getHouseholdId())))
          .isEqualTo(DENIED);
      assertThat(decide(device, new Intent.RenameProfile(personal.getId()))).isEqualTo(DENIED);
      assertThat(decide(device, new Intent.SetProfileLanguagePreferences(personal.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(device, new Intent.IssueAccountInvitation())).isEqualTo(DENIED);
      assertThat(decide(device, new Intent.RequestProfileShare(personal.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(device, new Intent.IssueShareCode(account.getHouseholdId())))
          .isEqualTo(DENIED);
      assertThat(decide(device, new Intent.InviteProfileManager(personal.getId())))
          .isEqualTo(DENIED);
      assertThat(decide(device, new Intent.LinkDevice(UUID.randomUUID()))).isEqualTo(DENIED);

      // Watching is what a TV is for: picker and selection stay open.
      assertThat(decide(device, new Intent.ViewProfilePicker())).isEqualTo(ALLOWED);
      assertThat(decide(device, new Intent.SelectProfile(personal.getId(), false)))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should deny Household rename when a HouseholdAdmin's session is on a linked Device")
    void shouldDenyHouseholdRenameWhenHouseholdAdminsSessionIsOnLinkedDevice() {
      var rename = new Intent.RenameHousehold(account.getHouseholdId());

      assertThat(decide(atHome(), rename)).as("the same Account elsewhere").isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), rename)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny Household rename when a ServerAdmin's session is on a linked Device")
    void shouldDenyHouseholdRenameWhenServerAdminsSessionIsOnLinkedDevice() {
      account.setServerAdmin(true);
      accounts.save(account);
      var renameAnyHousehold = new Intent.RenameHousehold(visitedHouseholdId);

      assertThat(decide(atHome(), renameAnyHousehold))
          .as("the same Account elsewhere")
          .isEqualTo(ALLOWED);
      assertThat(decide(onDevice(atHome()), renameAnyHousehold)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow pairing approval when the Account is enabled")
    void shouldAllowPairingApprovalWhenAccountEnabled() {
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(member(), new Intent.LinkDevice(UUID.randomUUID()))).isEqualTo(ALLOWED);

      account.setEnabled(false);
      accounts.save(account);
      assertThat(decide(member(), new Intent.LinkDevice(UUID.randomUUID()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should allow revocation when the caller is the Household admin or ServerAdmin")
    void shouldAllowRevocationWhenCallerHouseholdAdminOrServerAdmin() {
      var registration =
          registrations.save(
              DeviceRegistration.builder()
                  .esn("esn-1")
                  .displayName("Living Room TV")
                  .householdId(account.getHouseholdId())
                  .authorizingAccountId(UUID.randomUUID())
                  .build());

      assertThat(decide(atHome(), new Intent.RevokeDeviceRegistration(registration.getId())))
          .isEqualTo(ALLOWED);

      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.RevokeDeviceRegistration(registration.getId())))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.RevokeDeviceRegistration(registration.getId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.RevokeDeviceRegistration(UUID.randomUUID())))
          .isEqualTo(ALLOWED);

      // A registration that lost its Household proves nothing about any admin seat.
      account.setServerAdmin(false);
      account.setHouseholdRole(HouseholdRole.ADMIN);
      accounts.save(account);
      var orphaned =
          registrations.save(
              DeviceRegistration.builder()
                  .esn("esn-orphan")
                  .displayName("Detached TV")
                  .authorizingAccountId(UUID.randomUUID())
                  .build());
      assertThat(decide(atHome(), new Intent.RevokeDeviceRegistration(orphaned.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should allow Household ESN administration when the caller is a local admin or ServerAdmin")
    void shouldAllowHouseholdEsnAdministrationWhenCallerLocalAdminOrServerAdmin() {
      assertThat(decide(atHome(), new Intent.BlockEsn(account.getHouseholdId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.UnblockEsn(account.getHouseholdId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.ViewDeviceAdministration(account.getHouseholdId())))
          .isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.BlockEsn(visitedHouseholdId))).isEqualTo(DENIED);

      account.setServerAdmin(true);
      account.setHouseholdRole(HouseholdRole.MEMBER);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.BlockEsn(visitedHouseholdId))).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should allow the server-wide block when the ServerAdmin is freshly reauthenticated")
    void shouldAllowServerWideBlockWhenServerAdminFreshlyReauthenticated() {
      var block = new Intent.BlockEsnServerWide();

      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), block)).isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.UnblockEsnServerWide())).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), block)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), block)).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.UnblockEsnServerWide())).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.ViewServerDeviceAdministration())).isEqualTo(ALLOWED);
    }
  }

  @Nested
  @DisplayName("Server settings")
  class ServerSettingsAdministration {

    private final List<Intent.UnitIntent> serverSettingsIntents =
        List.of(
            new Intent.ViewEncoderPreset(),
            new Intent.ChangeEncoderPreset(),
            new Intent.ViewIdleSegmentRetention(),
            new Intent.ChangeIdleSegmentRetention(),
            new Intent.ViewNotificationRetention(),
            new Intent.ChangeNotificationRetention(),
            new Intent.ViewShareCodeLifetime(),
            new Intent.ChangeShareCodeLifetime(),
            new Intent.ViewInvitationLifetime(),
            new Intent.ChangeInvitationLifetime(),
            new Intent.ViewShareCodeLimit(),
            new Intent.ChangeShareCodeLimit());

    @Test
    @DisplayName("Should allow reading and changing server settings when the caller is ServerAdmin")
    void shouldAllowServerSettingsWhenCallerIsServerAdmin() {
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(serverSettingsIntents)
          .allSatisfy(intent -> assertThat(decide(atHome(), intent)).isEqualTo(ALLOWED));
    }

    @Test
    @DisplayName("Should deny server settings when the caller is not ServerAdmin")
    void shouldDenyServerSettingsWhenCallerIsNotServerAdmin() {
      assertThat(serverSettingsIntents)
          .allSatisfy(intent -> assertThat(decide(atHome(), intent)).isEqualTo(DENIED));
    }

    @Test
    @DisplayName("Should deny server settings when the ServerAdmin session is device-bound")
    void shouldDenyServerSettingsWhenServerAdminSessionIsDeviceBound() {
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(serverSettingsIntents)
          .allSatisfy(intent -> assertThat(decide(onDevice(atHome()), intent)).isEqualTo(DENIED));
    }

    @Test
    @DisplayName("Should deny server settings when the ServerAdmin Account is disabled")
    void shouldDenyServerSettingsWhenServerAdminAccountIsDisabled() {
      account.setServerAdmin(true);
      account.setEnabled(false);
      accounts.save(account);

      assertThat(serverSettingsIntents)
          .allSatisfy(intent -> assertThat(decide(atHome(), intent)).isEqualTo(DENIED));
    }
  }

  @Nested
  @DisplayName("Active streams")
  class ActiveStreams {

    private final Intent.UnitIntent viewActiveStreams = new Intent.ViewActiveStreams();

    @Test
    @DisplayName("Should allow viewing the active streams when the caller is ServerAdmin")
    void shouldAllowViewingTheActiveStreamsWhenTheCallerIsServerAdmin() {
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(decide(atHome(), viewActiveStreams)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny the active streams when the caller is not ServerAdmin")
    void shouldDenyTheActiveStreamsWhenTheCallerIsNotServerAdmin() {
      assertThat(decide(atHome(), viewActiveStreams)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny the active streams when the ServerAdmin session is device-bound")
    void shouldDenyTheActiveStreamsWhenTheServerAdminSessionIsDeviceBound() {
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(decide(onDevice(atHome()), viewActiveStreams)).isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("The Profiles an Account manages")
  class ManagedProfiles {

    private final Intent.UnitIntent viewManagedProfiles = new Intent.ViewManagedProfiles();

    @Test
    @DisplayName(
        "Should let an enabled Account list the Profiles it manages when its session is not"
            + " device-bound, whatever its Household role")
    void shouldLetAnEnabledAccountListTheProfilesItManagesWhenItsSessionIsNotDeviceBound() {
      assertThat(decide(atHome(), viewManagedProfiles)).isEqualTo(ALLOWED);
      assertThat(decide(member(), viewManagedProfiles)).isEqualTo(ALLOWED);
      assertThat(decide(visiting(), viewManagedProfiles)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName(
        "Should refuse the Profiles an Account manages when the session is device-bound, a"
            + " ServerAdmin's included")
    void shouldRefuseTheProfilesAnAccountManagesWhenTheSessionIsDeviceBound() {
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(decide(onDevice(atHome()), viewManagedProfiles)).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should refuse the Profiles an Account manages when the Account is disabled")
    void shouldRefuseTheProfilesAnAccountManagesWhenTheAccountIsDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(decide(atHome(), viewManagedProfiles)).isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Notifications")
  class Notifications {

    private final List<Intent.UnitIntent> notificationIntents =
        List.of(new Intent.ViewNotifications(), new Intent.MarkNotificationsRead());

    @Test
    @DisplayName(
        "Should let an enabled Account read and mark its own Notifications when its session is"
            + " not device-bound, with or without a selected Profile")
    void shouldLetAnEnabledAccountReadAndMarkItsOwnNotificationsWhenItsSessionIsNotDeviceBound() {
      var selected =
          identityBuilder().scope(TokenScope.PROFILE).profileId(personal.getId()).build();

      assertThat(notificationIntents)
          .hasSize(2)
          .allSatisfy(intent -> {
            assertThat(decide(atHome(), intent)).isEqualTo(ALLOWED);
            assertThat(decide(member(), intent)).isEqualTo(ALLOWED);
            assertThat(decide(visiting(), intent)).isEqualTo(ALLOWED);
            assertThat(decide(selected, intent)).isEqualTo(ALLOWED);
          });
    }

    @Test
    @DisplayName(
        "Should refuse every Notification action when the session is device-bound, a ServerAdmin's"
            + " included")
    void shouldRefuseEveryNotificationActionWhenTheSessionIsDeviceBound() {
      account.setServerAdmin(true);
      accounts.save(account);

      assertThat(notificationIntents)
          .hasSize(2)
          .allSatisfy(intent -> assertThat(decide(onDevice(atHome()), intent)).isEqualTo(DENIED));
    }

    @Test
    @DisplayName("Should refuse every Notification action when the Account is disabled")
    void shouldRefuseEveryNotificationActionWhenTheAccountIsDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(notificationIntents)
          .hasSize(2)
          .allSatisfy(intent -> assertThat(decide(atHome(), intent)).isEqualTo(DENIED));
    }
  }

  @Nested
  @DisplayName("Transfers and deletion")
  class TransfersAndDeletion {

    @Test
    @DisplayName("Should require a live ServerAdmin when an Account or Profile is transferred")
    void shouldRequireLiveServerAdminWhenAccountOrProfileIsTransferred() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());

      assertThat(decide(atHome(), new Intent.TransferAccount(account.getId()))).isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.TransferProfile(orphan.getId()))).isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), new Intent.TransferAccount(account.getId()))).isEqualTo(ALLOWED);
      assertThat(decide(atHome(), new Intent.TransferProfile(orphan.getId()))).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny transfers when the ServerAdmin Account is disabled")
    void shouldDenyTransfersWhenServerAdminAccountIsDisabled() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      account.setServerAdmin(true);
      account.setEnabled(false);
      accounts.save(account);

      assertThat(decide(atHome(), new Intent.TransferAccount(account.getId()))).isEqualTo(DENIED);
      assertThat(decide(atHome(), new Intent.TransferProfile(orphan.getId()))).isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should require a fresh ServerAdmin when an Account or Profile is deleted")
    void shouldRequireFreshServerAdminWhenAccountOrProfileIsDeleted() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      var administrativeAccountDeletion =
          new Intent.AdministrativelyDeleteAccount(UUID.randomUUID());
      var administrativeDeletion = new Intent.AdministrativelyDeleteProfile(orphan.getId());

      assertThat(
              decide(withReauthenticatedAt(atHome(), Instant.now()), administrativeAccountDeletion))
          .isEqualTo(DENIED);

      account.setServerAdmin(true);
      accounts.save(account);
      assertThat(decide(atHome(), administrativeAccountDeletion))
          .isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(atHome(), administrativeDeletion)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(
              decide(withReauthenticatedAt(atHome(), Instant.now()), administrativeAccountDeletion))
          .isEqualTo(ALLOWED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), administrativeDeletion))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny deletions when the ServerAdmin Account is disabled")
    void shouldDenyDeletionsWhenServerAdminAccountIsDisabled() {
      var orphan = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      account.setServerAdmin(true);
      account.setEnabled(false);
      accounts.save(account);
      var fresh = withReauthenticatedAt(atHome(), Instant.now());

      assertThat(decide(fresh, new Intent.AdministrativelyDeleteAccount(UUID.randomUUID())))
          .isEqualTo(DENIED);
      assertThat(decide(fresh, new Intent.AdministrativelyDeleteProfile(orphan.getId())))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName(
        "Should require fresh reauthentication when an eligible person deletes their own Account")
    void shouldRequireFreshReauthenticationWhenEligiblePersonDeletesOwnAccount() {
      var selfDeletion = new Intent.DeleteMyAccount();

      assertThat(decide(atHome(), selfDeletion)).isEqualTo(REAUTHENTICATION_REQUIRED);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), selfDeletion))
          .isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("Should deny self-deletion when the Personal Profile is restricted")
    void shouldDenySelfDeletionWhenPersonalProfileIsRestricted() {
      var selfDeletion = new Intent.DeleteMyAccount();

      personal.setMaximumAllowedRatingAge(12);
      profiles.save(personal);
      assertThat(decide(withReauthenticatedAt(atHome(), Instant.now()), selfDeletion))
          .isEqualTo(DENIED);
    }

    @Test
    @DisplayName("Should deny self-deletion when the Account is disabled")
    void shouldDenySelfDeletionWhenAccountIsDisabled() {
      account.setEnabled(false);
      accounts.save(account);

      assertThat(
              decide(withReauthenticatedAt(atHome(), Instant.now()), new Intent.DeleteMyAccount()))
          .isEqualTo(DENIED);
    }
  }

  @Nested
  @DisplayName("Batches of reads")
  class Batches {

    @Test
    @DisplayName(
        "Should allow exactly the reads each allowed alone when reads are decided in a batch")
    void shouldAllowExactlyTheReadsEachAllowedAloneWhenReadsAreDecidedInBatch() {
      var managed = managedBy(account, ProfileFixture.defaultProfileBuilder());
      var managedKid = managedBy(account, ProfileFixture.kidProfileBuilder());
      var hosted = profiles.save(ProfileFixture.defaultProfileBuilder().build());
      shares.share(hosted.getId(), account.getHouseholdId(), false);
      var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
      var reads =
          Set.<Intent.UnitIntent>of(
              new Intent.ViewProfileShares(personal.getId()),
              new Intent.ViewProfileShares(managed.getId()),
              new Intent.ViewProfileShares(managedKid.getId()),
              new Intent.ViewProfileShares(hosted.getId()),
              new Intent.ViewProfileShares(kid.getId()),
              new Intent.ViewProfileAdministration(hosted.getId()),
              new Intent.ViewProfileAdministration(kid.getId()),
              new Intent.ViewManagerInvitations(personal.getId()),
              new Intent.ViewManagerInvitations(managed.getId()),
              new Intent.ViewHouseholdAdministration(account.getHouseholdId()),
              new Intent.ViewHouseholdAdministration(visitedHouseholdId),
              new Intent.ViewHouseholdShareHistory(account.getHouseholdId()));

      var allowed = authorizationService.allowedAmong(atHome(), reads);

      assertThat(allowed)
          .isEqualTo(
              reads.stream()
                  .filter(read -> authorizationService.isAllowed(atHome(), read))
                  .collect(Collectors.toSet()))
          .contains(
              new Intent.ViewProfileShares(personal.getId()),
              new Intent.ViewProfileShares(managedKid.getId()),
              new Intent.ViewProfileAdministration(hosted.getId()),
              new Intent.ViewHouseholdAdministration(account.getHouseholdId()))
          .doesNotContain(
              new Intent.ViewProfileShares(hosted.getId()),
              new Intent.ViewProfileShares(kid.getId()),
              new Intent.ViewProfileAdministration(kid.getId()),
              new Intent.ViewHouseholdAdministration(visitedHouseholdId),
              new Intent.ViewHouseholdShareHistory(account.getHouseholdId()));
    }

    @Test
    @DisplayName(
        "Should not count a supervised Personal Profile as managed in a batch when its own Account"
            + " asks")
    void shouldNotCountSupervisedPersonalProfileAsManagedInBatchWhenItsOwnAccountAsks() {
      personal.setKind(ProfileKind.KID);
      profiles.save(personal);
      var reads = Set.<Intent.UnitIntent>of(new Intent.ViewProfileShares(personal.getId()));

      assertThat(authorizationService.allowedAmong(member(), reads)).isEmpty();
    }

    @Test
    @DisplayName("Should fail the whole batch closed when one of its Profiles does not exist")
    void shouldFailWholeBatchClosedWhenOneOfItsProfilesDoesNotExist() {
      var reads =
          Set.<Intent.UnitIntent>of(
              new Intent.ViewProfileShares(personal.getId()),
              new Intent.ViewProfileShares(UUID.randomUUID()));
      var identity = atHome();

      assertThatThrownBy(() -> authorizationService.allowedAmong(identity, reads))
          .isInstanceOf(AuthorizationUnavailableException.class);
    }

    @Test
    @DisplayName("Should fail the whole batch closed when a write is among its reads")
    void shouldFailWholeBatchClosedWhenWriteIsAmongItsReads() {
      var batch =
          Set.<Intent.UnitIntent>of(
              new Intent.ViewProfileShares(personal.getId()),
              new Intent.RequestProfileShare(personal.getId()));
      var identity = atHome();

      assertThatThrownBy(() -> authorizationService.allowedAmong(identity, batch))
          .isInstanceOf(AuthorizationUnavailableException.class);
    }

    private Profile managedBy(UserAccount manager, Profile.ProfileBuilder<?, ?> builder) {
      var profile = profiles.save(builder.build());
      managers.save(
          ProfileManager.builder().accountId(manager.getId()).profileId(profile.getId()).build());
      return profile;
    }
  }

  private AuthenticatedIdentity withReauthenticatedAt(AuthenticatedIdentity base, Instant at) {
    return AuthenticatedIdentity.builder()
        .accountId(base.accountId())
        .authSessionId(base.authSessionId())
        .scope(base.scope())
        .householdId(base.householdId())
        .householdRole(base.householdRole())
        .contextHouseholdId(base.contextHouseholdId())
        .profileId(base.profileId())
        .reauthenticatedAt(Optional.of(at))
        .build();
  }

  private AuthenticatedIdentity onDevice(AuthenticatedIdentity base) {
    return AuthenticatedIdentity.builder()
        .accountId(base.accountId())
        .authSessionId(base.authSessionId())
        .scope(base.scope())
        .householdId(base.householdId())
        .householdRole(base.householdRole())
        .contextHouseholdId(base.contextHouseholdId())
        .profileId(base.profileId())
        .reauthenticatedAt(base.reauthenticatedAt())
        .registrationId(Optional.of(UUID.randomUUID()))
        .build();
  }

  private AuthenticatedIdentity atHome() {
    return identityBuilder().build();
  }

  private AuthenticatedIdentity member() {
    return identityBuilder().householdRole(HouseholdRole.MEMBER).build();
  }

  private AuthenticatedIdentity visiting() {
    return identityBuilder().contextHouseholdId(visitedHouseholdId).build();
  }

  private AuthenticatedIdentity watching(UUID profileId) {
    return AuthenticatedIdentity.builder()
        .accountId(account.getId())
        .authSessionId(session.getId())
        .scope(TokenScope.PLAYBACK)
        .householdId(account.getHouseholdId())
        .householdRole(HouseholdRole.ADMIN)
        .contextHouseholdId(account.getHouseholdId())
        .profileId(profileId)
        .streamSessionId(UUID.randomUUID())
        .build();
  }

  private Decision<AuthorizationUnit> decide(
      AuthenticatedIdentity identity, Intent.UnitIntent intent) {
    return authorizationService.decide(identity, intent);
  }

  private Decision<ProfilePolicyTransition> decide(
      AuthenticatedIdentity identity, Intent.ProfilePolicyChange intent) {
    return authorizationService.decide(identity, intent);
  }

  private AuthenticatedIdentity.AuthenticatedIdentityBuilder identityBuilder() {
    return AuthenticatedIdentity.builder()
        .accountId(account.getId())
        .authSessionId(session.getId())
        .scope(TokenScope.ACCOUNT)
        .householdId(account.getHouseholdId())
        .householdRole(HouseholdRole.ADMIN)
        .contextHouseholdId(account.getHouseholdId());
  }
}
