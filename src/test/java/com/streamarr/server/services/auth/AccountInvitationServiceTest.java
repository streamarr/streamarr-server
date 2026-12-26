package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.auth.AccountInvitation;
import com.streamarr.server.domain.auth.AccountInvitationMode;
import com.streamarr.server.domain.auth.AccountInvitationShareHousehold;
import com.streamarr.server.domain.auth.AccountInvitationStatus;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialAttemptResult;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.InvalidOneTimeCodeException;
import com.streamarr.server.exceptions.InvitationNotAcceptableException;
import com.streamarr.server.exceptions.TooManyCredentialAttemptsException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAccountInvitationRepository;
import com.streamarr.server.fakes.FakeAccountInvitationShareHouseholdRepository;
import com.streamarr.server.fakes.FakeAuthSessionRepository;
import com.streamarr.server.fakes.FakeCredentialAttemptRepository;
import com.streamarr.server.fakes.FakeHouseholdRepository;
import com.streamarr.server.fakes.FakeProfileHouseholdShareRepository;
import com.streamarr.server.fakes.FakeProfileManagerInvitationRepository;
import com.streamarr.server.fakes.FakeProfileManagerRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeRefreshTokenRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fakes.PlainPasswordEncoder;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.CredentialCodeProperties;
import com.streamarr.server.services.auth.AccountInvitationService.AcceptInvitationCommand;
import com.streamarr.server.services.auth.AccountInvitationService.InvitationCodeCommand;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.mutation.ConstraintViolationTranslator;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Invitation operations authenticated by code, tested with fakes: code resolution (throttled,
 * constant failure answer), the successful acceptance creating the Account, Profile, and
 * relationships atomically, and the first Account of an empty Household becoming HouseholdAdmin.
 */
@Tag("UnitTest")
@DisplayName("Account Invitation Service Tests")
class AccountInvitationServiceTest {

  private static final Instant NOW = Instant.parse("2026-08-19T12:00:00Z");
  private static final Duration INVITATION_LIFETIME = Duration.ofDays(2);

  private final FakeAccountInvitationRepository invitations = new FakeAccountInvitationRepository();
  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository();
  private final FakeProfileRepository profiles = new FakeProfileRepository();
  private final FakeProfileManagerRepository managers = new FakeProfileManagerRepository();
  private final CapturingEventPublisher managerEvents = new CapturingEventPublisher();
  private final FakeProfileManagerInvitationRepository managerInvitations =
      new FakeProfileManagerInvitationRepository();
  private final FakeProfileHouseholdShareRepository shares =
      new FakeProfileHouseholdShareRepository();
  private final FakeAuthSessionRepository sessions = new FakeAuthSessionRepository();
  private final FakeAccountInvitationShareHouseholdRepository shareHouseholds =
      new FakeAccountInvitationShareHouseholdRepository();
  private final FakeHouseholdRepository households = new FakeHouseholdRepository();
  private final FakeRefreshTokenRepository refreshTokens = new FakeRefreshTokenRepository();
  private final OpaqueOneTimeCodes opaqueCodes = new OpaqueOneTimeCodes();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
  private final FakeCredentialAttemptRepository credentialAttempts =
      new FakeCredentialAttemptRepository();
  private final CapturingEventPublisher shareEvents = new CapturingEventPublisher();

  private final AccountInvitationService service = serviceUsing(accounts);

  @Test
  @DisplayName("Should preview the decision details when an invitation code is presented")
  void shouldPreviewDecisionDetailsWhenInvitationCodeIsPresented() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());

    var preview = lookup(issued.code());

    assertThat(preview.householdName()).isEqualTo("Home");
    assertThat(preview.profileName()).isEqualTo("Kai");
    assertThat(preview.householdRole()).isEqualTo(HouseholdRole.MEMBER);
  }

  @Test
  @DisplayName(
      "Should create the Account, Profile, and relationships when an invitation is accepted")
  void shouldCreateWholeIdentityShapeWhenInvitationIsAccepted() {
    // The Household already has a member, so the invited role is honored as-is.
    var localManager = accounts.save(AccountFixture.defaultAccountBuilder().build());
    var issued =
        pendingInvitation(
            pendingInvitationBuilder()
                .localManagerId(localManager.getId())
                .householdId(localManager.getHouseholdId())
                .build());

    var accepted =
        service.accept(
            AcceptInvitationCommand.builder()
                .code(issued.code())
                .displayName("Kai H")
                .password("a strong passphrase")
                .deviceName("web")
                .ipAddress("192.0.2.25")
                .build());

    var account = accepted.account();
    assertThat(account.getEmail()).isEqualTo("kai@example.com");
    assertThat(account.getHouseholdRole()).isEqualTo(HouseholdRole.MEMBER);
    assertThat(account.getPasswordHash()).isNotEqualTo("a strong passphrase");
    var profile = profiles.findById(account.getPersonalProfileId()).orElseThrow();
    assertThat(profile.getName()).isEqualTo("Kai");
    assertThat(shares.isActivelyShared(profile.getId(), account.getHouseholdId())).isTrue();
    assertThat(managers.existsByAccountIdAndProfileId(localManager.getId(), profile.getId()))
        .isTrue();
    assertThat(managerEvents.getEventsOfType(ProfileManagerChangedEvent.class))
        .containsExactly(new ProfileManagerChangedEvent(profile.getId(), localManager.getId()));
    assertThat(accepted.rawRefreshToken()).isNotBlank();
    assertThat(invitations.findAll().getFirst().getStatus())
        .isEqualTo(AccountInvitationStatus.ACCEPTED);

    var consumed = issued.code();
    assertThatThrownBy(() -> lookup(consumed)).isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @ParameterizedTest(name = "Should refuse acceptance when {0} fails at commit")
  @MethodSource("householdInvariantFailures")
  @DisplayName("Should refuse acceptance with a typed conflict when a Household invariant fails")
  void shouldRefuseAcceptanceWithTypedConflictWhenHouseholdInvariantFails(
      InvariantFailure failure) {
    var serviceWithViolatedInvariant =
        serviceUsing(new ConstraintViolatingUserAccountRepository(failure.constraint()));
    var issued = pendingInvitation(pendingInvitationBuilder().build());
    var command = acceptCommand(issued.code());

    assertThatThrownBy(() -> serviceWithViolatedInvariant.accept(command))
        .isInstanceOf(InvitationNotAcceptableException.class)
        .hasMessage(failure.message());
  }

  private static Stream<InvariantFailure> householdInvariantFailures() {
    return Stream.of(
        new InvariantFailure(
            "chk_household_profile_names_unique",
            "The Profile name is no longer available in the Household."),
        new InvariantFailure(
            "chk_profile_home_anchor", "The required Profile manager is no longer eligible."),
        new InvariantFailure(
            "chk_restricted_account_holds_no_authority",
            "A restricted Profile cannot hold Household authority."));
  }

  @Test
  @DisplayName("Should fail loudly when a pending invitation has no target Household")
  void shouldFailLoudlyWhenPendingInvitationHasNoTargetHousehold() {
    // V058 makes a PENDING row without a Household impossible; reaching it is corruption, not a
    // wrong code.
    var issued = pendingInvitation(pendingInvitationBuilder().householdId(null).build());
    var command = acceptCommand(issued.code());

    assertThatThrownBy(() -> service.accept(command))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(invitations.findAll().getFirst().getId().toString());
  }

  @Test
  @DisplayName("Should fail loudly when the Household guard row is missing at acceptance")
  void shouldFailLoudlyWhenHouseholdGuardRowIsMissingAtAcceptance() {
    var serviceWithoutGuardRow = serviceUsing(new GuardlessUserAccountRepository());
    var issued = pendingInvitation(pendingInvitationBuilder().build());
    var command = acceptCommand(issued.code());

    assertThatThrownBy(() -> serviceWithoutGuardRow.accept(command))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("household_guard");
  }

  @Test
  @DisplayName("Should announce the membership share when an invitation creates the Account")
  void shouldAnnounceMembershipShareWhenInvitationCreatesAccount() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());

    var account = service.accept(acceptCommand(issued.code())).account();

    var membership =
        shares
            .findByProfileIdAndHouseholdIdAndStatus(
                account.getPersonalProfileId(), account.getHouseholdId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();
    assertThat(announcedShares()).containsExactly(ChangedShare.of(membership));
  }

  @Test
  @DisplayName("Should make the first Account HouseholdAdmin when the Household is empty")
  void shouldMakeFirstAccountHouseholdAdminWhenHouseholdIsEmpty() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());

    var accepted =
        service.accept(
            AcceptInvitationCommand.builder()
                .code(issued.code())
                .displayName("Kai H")
                .password("a strong passphrase")
                .deviceName("web")
                .ipAddress("192.0.2.25")
                .build());

    assertThat(accepted.account().getHouseholdRole()).isEqualTo(HouseholdRole.ADMIN);
  }

  @Test
  @DisplayName("Should answer later presentations as invalid when an invitation is declined")
  void shouldAnswerLaterPresentationsAsInvalidWhenInvitationIsDeclined() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());

    decline(issued.code());

    assertThat(invitations.findAll().getFirst().getStatus())
        .isEqualTo(AccountInvitationStatus.DECLINED);
    var consumed = issued.code();
    assertThatThrownBy(() -> decline(consumed)).isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName("Should answer every miss the same way when an invitation code is invalid")
  void shouldAnswerEveryMissTheSameWayWhenInvitationCodeIsInvalid() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());
    var expired = invitations.findAll().getFirst();
    var wrongSecret = expired.getPublicId() + ".not-the-secret";

    assertThatThrownBy(() -> lookup("not-even-a-code"))
        .isInstanceOf(InvalidOneTimeCodeException.class);
    assertThatThrownBy(() -> lookup("unknown.secret"))
        .isInstanceOf(InvalidOneTimeCodeException.class);
    assertThatThrownBy(() -> lookup(wrongSecret)).isInstanceOf(InvalidOneTimeCodeException.class);

    expired.setExpiresAt(NOW.minusSeconds(1));
    var expiredCode = issued.code();
    assertThatThrownBy(() -> lookup(expiredCode)).isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName("Should refuse the code when the journal blocks the invitation's attempts")
  void shouldRefuseCodeWhenJournalBlocksInvitationAttempts() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());
    credentialAttempts.rejectReservations(Duration.ofMinutes(15));

    // The right code no longer helps once this invitation's attempt limit is exhausted.
    var throttled = issued.code();
    assertThatThrownBy(() -> lookup(throttled))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
    assertThat(credentialAttempts.attempts()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse the code when five wrong secrets hit the same invitation")
  void shouldRefuseCodeWhenFiveWrongSecretsHitSameInvitation() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());
    var publicId = invitations.findAll().getFirst().getPublicId();
    for (var attempt = 0; attempt < 5; attempt++) {
      var guess = publicId + ".guess-" + attempt;
      assertThatThrownBy(() -> lookup(guess)).isInstanceOf(InvalidOneTimeCodeException.class);
    }

    var correct = issued.code();
    assertThatThrownBy(() -> lookup(correct))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
  }

  @Test
  @DisplayName(
      "Should journal a success against the invitation when the correct code is presented"
          + " repeatedly")
  void shouldJournalSuccessAgainstInvitationWhenCorrectCodeIsPresentedRepeatedly() {
    var issued = pendingInvitation(pendingInvitationBuilder().build());
    var invitationId = invitations.findAll().getFirst().getId();

    lookup(issued.code());
    lookup(issued.code());

    assertThat(credentialAttempts.attempts())
        .hasSize(2)
        .allSatisfy(attempt -> {
          assertThat(attempt.metadata())
              .isEqualTo(
                  CredentialAttemptMetadata.builder()
                      .kind(CredentialKind.ACCOUNT_INVITATION_CODE)
                      .credentialId(invitationId)
                      .ipAddress("192.0.2.25")
                      .build());
          assertThat(attempt.result()).isEqualTo(CredentialAttemptResult.SUCCEEDED);
        });
  }

  @Test
  @DisplayName("Should journal a failure with no target when the public id is unknown")
  void shouldJournalFailureWithNoTargetWhenPublicIdIsUnknown() {
    assertThatThrownBy(() -> lookup("unknown.secret"))
        .isInstanceOf(InvalidOneTimeCodeException.class);

    assertThat(credentialAttempts.attempts())
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.metadata())
              .isEqualTo(
                  CredentialAttemptMetadata.builder()
                      .kind(CredentialKind.ACCOUNT_INVITATION_CODE)
                      .ipAddress("192.0.2.25")
                      .build());
          assertThat(attempt.result()).isEqualTo(CredentialAttemptResult.FAILED);
        });
  }

  private AccountInvitationService serviceUsing(FakeUserAccountRepository accountRepository) {
    return new AccountInvitationService(
        invitations,
        accountRepository,
        profiles,
        managers,
        new ProfileManagerLifecycle(managers, managerEvents),
        new ProfileManagerInvitationLifecycle(managerInvitations, new CapturingEventPublisher()),
        shares,
        new ProfileShareLifecycle(shares, shareEvents),
        shareHouseholds,
        households,
        sessions,
        new RefreshTokenService(
            sessions,
            refreshTokens,
            AuthTokenProperties.builder()
                .accessTokenTtl(Duration.ofMinutes(10))
                .refreshTokenTtl(Duration.ofDays(30))
                .rotationGrace(Duration.ofSeconds(30))
                .build(),
            clock,
            new TokenReuseRevoker(new TokenReuseRevocationWriter(sessions, refreshTokens))),
        opaqueCodes,
        credentialAttempts.gate(clock),
        new PlainPasswordEncoder(),
        new TransactionTemplate(new FakeTransactionManager()),
        new ConstraintViolationTranslator(),
        CredentialCodeProperties.builder()
            .passwordResetTtl(Duration.ofHours(1))
            .replacementLockTimeout(Duration.ofSeconds(5))
            .build(),
        () -> INVITATION_LIFETIME,
        clock);
  }

  @Test
  @DisplayName("Should link the Profile and create its structural home share when LINK wins")
  void shouldLinkProfileAndCreateStructuralHomeShareWhenLinkWins() {
    var fixture = linkAcceptanceFixture();

    var accepted = service.accept(acceptCommand(fixture.code()));

    assertThat(accepted.account().getPersonalProfileId()).isEqualTo(fixture.profileId());
    assertThat(profiles.count()).isEqualTo(1);
    var homeShare =
        shares.findAll().stream()
            .filter(share -> share.getHouseholdId().equals(fixture.homeHouseholdId()))
            .findFirst()
            .orElseThrow();
    assertThat(homeShare.getStatus()).isEqualTo(ProfileShareStatus.ACTIVE);
    assertThat(homeShare.isStructural()).isTrue();
    assertThat(managerEvents.getEventsOfType(ProfileManagerChangedEvent.class))
        .as("the new own Account manages its unrestricted Profile")
        .containsExactly(
            new ProfileManagerChangedEvent(fixture.profileId(), accepted.account().getId()));
  }

  @Test
  @DisplayName("Should end every visit and clear only visiting selections when LINK wins")
  void shouldEndEveryVisitAndClearOnlyVisitingSelectionsWhenLinkWins() {
    var fixture = linkAcceptanceFixture();

    service.accept(acceptCommand(fixture.code()));

    assertThat(fixture.visitIds())
        .allSatisfy(visitId ->
            assertThat(shares.findById(visitId).orElseThrow().getStatus())
                .isEqualTo(ProfileShareStatus.ENDED));
    assertThat(fixture.visitingSessionIds())
        .allSatisfy(sessionId ->
            assertThat(sessions.findById(sessionId).orElseThrow().getSelectedProfileId()).isNull());
    assertThat(sessions.findById(fixture.homeSessionId()).orElseThrow().getSelectedProfileId())
        .isEqualTo(fixture.profileId());
  }

  @Test
  @DisplayName("Should invalidate every pending share request when LINK wins")
  void shouldInvalidateEveryPendingShareRequestWhenLinkWins() {
    var fixture = linkAcceptanceFixture();

    service.accept(acceptCommand(fixture.code()));

    assertThat(fixture.pendingShareRequestIds())
        .allSatisfy(shareRequestId ->
            assertThat(shares.findById(shareRequestId).orElseThrow().getStatus())
                .isEqualTo(ProfileShareStatus.INVALIDATED));
  }

  @Test
  @DisplayName("Should send every recorded Household one share request when LINK wins")
  void shouldSendEveryRecordedHouseholdOneShareRequestWhenLinkWins() {
    var fixture = linkAcceptanceFixture();

    var accepted = service.accept(acceptCommand(fixture.code()));

    var requestedAgain =
        shares.findAll().stream()
            .filter(share -> fixture.householdIdsToRequestAgain().contains(share.getHouseholdId()))
            .filter(share -> share.getStatus() == ProfileShareStatus.PENDING)
            .toList();
    assertThat(requestedAgain)
        .extracting(ProfileHouseholdShare::getHouseholdId)
        .containsExactlyInAnyOrderElementsOf(fixture.householdIdsToRequestAgain());
    assertThat(requestedAgain)
        .hasSize(2)
        .allSatisfy(share -> {
          assertThat(share.getRequestedByAccountId()).isEqualTo(accepted.account().getId());
          assertThat(share.getExpiresAt()).isEqualTo(NOW.plus(INVITATION_LIFETIME));
        });
  }

  @Test
  @DisplayName("Should omit a share request when Profile removal invalidates its invitation plan")
  void shouldOmitShareRequestWhenProfileRemovalInvalidatesInvitationPlan() {
    var fixture = linkAcceptanceFixture();
    var removedHouseholdId = fixture.householdIdsToRequestAgain().getFirst();
    var retainedHouseholdId = fixture.householdIdsToRequestAgain().getLast();
    assertThat(shares.tryEndActive(fixture.visitIds().getFirst(), NOW)).isPresent();
    shareHouseholds.findByInvitationId(invitations.findAll().getFirst().getId()).stream()
        .filter(household -> household.getHouseholdId().equals(removedHouseholdId))
        .forEach(shareHouseholds::delete);

    var preview = lookup(fixture.code());
    service.accept(acceptCommand(fixture.code()));

    assertThat(preview.householdsToRequestAgain()).containsExactly("Lodge");
    assertThat(
            shares.findByProfileIdAndHouseholdIdAndStatus(
                fixture.profileId(), removedHouseholdId, ProfileShareStatus.PENDING))
        .isEmpty();
    assertThat(
            shares.findByProfileIdAndHouseholdIdAndStatus(
                fixture.profileId(), retainedHouseholdId, ProfileShareStatus.PENDING))
        .isPresent();
  }

  @Test
  @DisplayName(
      "Should attribute a restricted Profile's share request to the invitation issuer when LINK"
          + " wins")
  void shouldAttributeRestrictedProfilesShareRequestToInvitationIssuerWhenLinkWins() {
    var fixture = linkAcceptanceFixture();
    profiles.findById(fixture.profileId()).orElseThrow().setKind(ProfileKind.KID);
    var issuerAccountId = invitations.findAll().getFirst().getIssuerAccountId();

    service.accept(acceptCommand(fixture.code()));

    assertThat(shares.findAll())
        .filteredOn(share -> fixture.householdIdsToRequestAgain().contains(share.getHouseholdId()))
        .filteredOn(share -> share.getStatus() == ProfileShareStatus.PENDING)
        .extracting(ProfileHouseholdShare::getRequestedByAccountId)
        .containsOnly(issuerAccountId);
    assertThat(managerEvents.getEventsOfType(ProfileManagerChangedEvent.class))
        .as("the Account of a restricted Profile does not manage it")
        .isEmpty();
  }

  @Test
  @DisplayName("Should announce every share that LINK changes when it wins")
  void shouldAnnounceEveryShareThatLinkChangesWhenItWins() {
    var fixture = linkAcceptanceFixture();
    var sharesBefore =
        shares.findAll().stream()
            .filter(share -> share.getProfileId().equals(fixture.profileId()))
            .toList();

    service.accept(acceptCommand(fixture.code()));

    var requestedAgain =
        shares.findAll().stream()
            .filter(share -> fixture.householdIdsToRequestAgain().contains(share.getHouseholdId()))
            .filter(share -> share.getStatus() == ProfileShareStatus.PENDING)
            .toList();
    // The home share, both visits and both pending share requests change, and the two sent again
    // are new; each is announced with the status the link left it in.
    assertThat(announcedShares())
        .containsExactlyInAnyOrderElementsOf(
            Stream.concat(sharesBefore.stream(), requestedAgain.stream())
                .map(ChangedShare::of)
                .toList());
    assertThat(requestedAgain).hasSize(fixture.householdIdsToRequestAgain().size());
  }

  private List<ChangedShare> announcedShares() {
    return shareEvents.getEventsOfType(ProfileShareChangedEvent.class).stream()
        .map(ProfileShareChangedEvent::share)
        .toList();
  }

  private LinkAcceptanceFixture linkAcceptanceFixture() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var previous =
        households.save(HouseholdFixture.defaultHouseholdBuilder().name("Cabin").build());
    var otherPrevious =
        households.save(HouseholdFixture.defaultHouseholdBuilder().name("Lodge").build());
    var third = households.save(HouseholdFixture.defaultHouseholdBuilder().name("Third").build());
    var fourth = households.save(HouseholdFixture.defaultHouseholdBuilder().name("Fourth").build());
    var orphan =
        profiles.save(
            ProfileFixture.defaultProfileBuilder().householdId(home.getId()).name("Joe").build());
    accounts.save(AccountFixture.defaultAccountBuilder().householdId(home.getId()).build());
    shares.share(orphan.getId(), home.getId(), false);
    var firstVisit = shares.share(orphan.getId(), previous.getId(), false);
    var secondVisit = shares.share(orphan.getId(), otherPrevious.getId(), false);
    var firstPendingShareRequest =
        shares.save(
            ProfileHouseholdShare.builder()
                .profileId(orphan.getId())
                .householdId(third.getId())
                .status(ProfileShareStatus.PENDING)
                .expiresAt(NOW.plus(Duration.ofDays(7)))
                .build());
    var secondPendingShareRequest =
        shares.save(
            ProfileHouseholdShare.builder()
                .profileId(orphan.getId())
                .householdId(fourth.getId())
                .status(ProfileShareStatus.PENDING)
                .expiresAt(NOW.plus(Duration.ofDays(7)))
                .build());
    var firstWatching =
        sessions.save(
            AuthSession.builder()
                .accountId(UUID.randomUUID())
                .contextHouseholdId(previous.getId())
                .selectedProfileId(orphan.getId())
                .deviceName("tv")
                .build());
    var secondWatching =
        sessions.save(
            AuthSession.builder()
                .accountId(UUID.randomUUID())
                .contextHouseholdId(otherPrevious.getId())
                .selectedProfileId(orphan.getId())
                .deviceName("tablet")
                .build());
    var homeWatching =
        sessions.save(
            AuthSession.builder()
                .accountId(UUID.randomUUID())
                .contextHouseholdId(home.getId())
                .selectedProfileId(orphan.getId())
                .deviceName("phone")
                .build());
    var issued =
        pendingLinkInvitation(
            LinkInvitationFixture.builder()
                .profileId(orphan.getId())
                .householdId(home.getId())
                .householdsToRequestAgain(
                    List.of(
                        HouseholdToRequestAgainFixture.builder()
                            .householdId(previous.getId())
                            .householdName(previous.getName())
                            .build(),
                        HouseholdToRequestAgainFixture.builder()
                            .householdId(otherPrevious.getId())
                            .householdName(otherPrevious.getName())
                            .build()))
                .build());

    return LinkAcceptanceFixture.builder()
        .profileId(orphan.getId())
        .homeHouseholdId(home.getId())
        .visitIds(List.of(firstVisit.getId(), secondVisit.getId()))
        .pendingShareRequestIds(
            List.of(firstPendingShareRequest.getId(), secondPendingShareRequest.getId()))
        .visitingSessionIds(List.of(firstWatching.getId(), secondWatching.getId()))
        .homeSessionId(homeWatching.getId())
        .householdIdsToRequestAgain(List.of(previous.getId(), otherPrevious.getId()))
        .code(issued.code())
        .build();
  }

  @Test
  @DisplayName("Should invalidate rival LINK invitations for the Profile when one wins")
  void shouldInvalidateRivalLinkInvitationsForProfileWhenOneWins() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var orphan =
        profiles.save(ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    accounts.save(AccountFixture.defaultAccountBuilder().householdId(home.getId()).build());
    var fixture =
        LinkInvitationFixture.builder().profileId(orphan.getId()).householdId(home.getId()).build();
    var winner = pendingLinkInvitation(fixture);
    pendingLinkInvitation(fixture);

    service.accept(acceptCommand(winner.code()));

    var statuses = invitations.findAll().stream().map(AccountInvitation::getStatus).toList();
    assertThat(statuses)
        .containsExactlyInAnyOrder(
            AccountInvitationStatus.ACCEPTED, AccountInvitationStatus.INVALIDATED);
  }

  @Test
  @DisplayName("Should reject a LINK acceptance when the Profile is already linked")
  void shouldRejectLinkAcceptanceWhenProfileAlreadyLinked() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var orphan =
        profiles.save(ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    accounts.save(AccountFixture.defaultAccountBuilder().householdId(home.getId()).build());
    var issued =
        pendingLinkInvitation(
            LinkInvitationFixture.builder()
                .profileId(orphan.getId())
                .householdId(home.getId())
                .build());
    accounts.save(AccountFixture.defaultAccountBuilder().personalProfileId(orphan.getId()).build());

    var linkedCommand = acceptCommand(issued.code());
    assertThatThrownBy(() -> service.accept(linkedCommand))
        .isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName("Should reject LINK acceptance when the Profile moves after invitation")
  void shouldRejectLinkAcceptanceWhenProfileMovesAfterInvitation() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var destination = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var orphan =
        profiles.save(ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    accounts.save(AccountFixture.defaultAccountBuilder().householdId(home.getId()).build());
    var issued =
        pendingLinkInvitation(
            LinkInvitationFixture.builder()
                .profileId(orphan.getId())
                .householdId(home.getId())
                .build());
    orphan.setHouseholdId(destination.getId());

    var command = acceptCommand(issued.code());

    assertThatThrownBy(() -> service.accept(command))
        .isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName(
      "Should reject LINK acceptance when a restricted Profile would become the first Account")
  void shouldRejectLinkAcceptanceWhenRestrictedProfileWouldBecomeFirstAccount() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var orphan =
        profiles.save(ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    var resident =
        accounts.save(AccountFixture.defaultAccountBuilder().householdId(home.getId()).build());
    var issued =
        pendingLinkInvitation(
            LinkInvitationFixture.builder()
                .profileId(orphan.getId())
                .householdId(home.getId())
                .build());
    orphan.setKind(ProfileKind.KID);
    accounts.deleteById(resident.getId());

    var command = acceptCommand(issued.code());

    assertThatThrownBy(() -> service.accept(command))
        .isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName("Should reject a lookup when the LINK Profile no longer exists")
  void shouldRejectLookupWhenLinkProfileNoLongerExists() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var vanished =
        pendingLinkInvitation(LinkInvitationFixture.builder().householdId(home.getId()).build());
    var vanishedCode = vanished.code();
    assertThatThrownBy(() -> lookup(vanishedCode)).isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName("Should reject an acceptance when the LINK Profile no longer exists")
  void shouldRejectAcceptanceWhenLinkProfileNoLongerExists() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var vanished =
        pendingLinkInvitation(LinkInvitationFixture.builder().householdId(home.getId()).build());
    var vanishedCode = vanished.code();
    var vanishedCommand = acceptCommand(vanishedCode);
    assertThatThrownBy(() -> service.accept(vanishedCommand))
        .isInstanceOf(InvalidOneTimeCodeException.class);
  }

  @Test
  @DisplayName(
      "Should preview remaining managers, ending visits, and Households to request again when"
          + " looking up a LINK invitation")
  void
      shouldPreviewRemainingManagersEndingVisitsAndHouseholdsToRequestAgainWhenLookingUpLinkInvitation() {
    var home = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var previous =
        households.save(HouseholdFixture.defaultHouseholdBuilder().name("Cabin").build());
    var orphan =
        profiles.save(ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    var manager =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(home.getId())
                .displayName("Nina")
                .build());
    managers.save(
        ProfileManager.builder().accountId(manager.getId()).profileId(orphan.getId()).build());
    shares.share(orphan.getId(), previous.getId(), false);
    var issued =
        pendingLinkInvitation(
            LinkInvitationFixture.builder()
                .profileId(orphan.getId())
                .householdId(home.getId())
                .householdsToRequestAgain(
                    List.of(
                        HouseholdToRequestAgainFixture.builder()
                            .householdId(previous.getId())
                            .householdName(previous.getName())
                            .build()))
                .build());

    var preview = lookup(issued.code());

    assertThat(preview.mode()).isEqualTo(AccountInvitationMode.LINK);
    assertThat(preview.remainingManagers()).containsExactly("Nina");
    assertThat(preview.householdsLosingProfileAccess()).containsExactly("Cabin");
    assertThat(preview.householdsToRequestAgain()).containsExactly("Cabin");
  }

  private OpaqueOneTimeCodes.IssuedCode pendingLinkInvitation(LinkInvitationFixture fixture) {
    var issued = opaqueCodes.issue();
    var invitation =
        invitations.save(
            AccountInvitation.builder()
                .recipientEmail("joe@example.com")
                .householdId(fixture.householdId())
                .householdName("Home")
                .householdRole(HouseholdRole.MEMBER)
                .mode(AccountInvitationMode.LINK)
                .profileId(fixture.profileId())
                .profileName("Joe")
                .profileKind(ProfileKind.ADULT)
                .issuerAccountId(UUID.randomUUID())
                .expiresAt(NOW.plus(Duration.ofDays(7)))
                .publicId(issued.publicId())
                .secretDigest(issued.digest())
                .build());
    if (fixture.householdsToRequestAgain() != null) {
      for (var household : fixture.householdsToRequestAgain()) {
        shareHouseholds.save(
            AccountInvitationShareHousehold.builder()
                .invitationId(invitation.getId())
                .householdId(household.householdId())
                .householdName(household.householdName())
                .build());
      }
    }

    return issued;
  }

  @Builder
  private record LinkInvitationFixture(
      UUID profileId,
      UUID householdId,
      List<HouseholdToRequestAgainFixture> householdsToRequestAgain) {}

  @Builder
  private record HouseholdToRequestAgainFixture(UUID householdId, String householdName) {}

  @Builder
  private record LinkAcceptanceFixture(
      UUID profileId,
      UUID homeHouseholdId,
      List<UUID> visitIds,
      List<UUID> pendingShareRequestIds,
      List<UUID> visitingSessionIds,
      UUID homeSessionId,
      List<UUID> householdIdsToRequestAgain,
      String code) {}

  private static AcceptInvitationCommand acceptCommand(String code) {
    return AcceptInvitationCommand.builder()
        .code(code)
        .displayName("Kai H")
        .password("a strong passphrase")
        .deviceName("web")
        .ipAddress("192.0.2.25")
        .build();
  }

  private AccountInvitationService.InvitationPreview lookup(String code) {
    return service.lookup(codeCommand(code));
  }

  private void decline(String code) {
    service.decline(codeCommand(code));
  }

  private static InvitationCodeCommand codeCommand(String code) {
    return InvitationCodeCommand.builder().code(code).ipAddress("192.0.2.25").build();
  }

  private PendingInvitation.PendingInvitationBuilder pendingInvitationBuilder() {
    return PendingInvitation.builder().role(HouseholdRole.MEMBER).householdId(UUID.randomUUID());
  }

  private OpaqueOneTimeCodes.IssuedCode pendingInvitation(PendingInvitation invitation) {
    var issued = opaqueCodes.issue();
    invitations.save(
        AccountInvitation.builder()
            .recipientEmail("kai@example.com")
            .householdId(invitation.householdId())
            .householdName("Home")
            .householdRole(invitation.role())
            .profileName("Kai")
            .profileKind(ProfileKind.ADULT)
            .localManagerAccountId(invitation.localManagerId())
            .issuerAccountId(UUID.randomUUID())
            .expiresAt(NOW.plus(Duration.ofDays(7)))
            .publicId(issued.publicId())
            .secretDigest(issued.digest())
            .build());
    return issued;
  }

  @Builder
  private record PendingInvitation(HouseholdRole role, UUID localManagerId, UUID householdId) {}

  private record InvariantFailure(String constraint, String message) {
    @Override
    public String toString() {
      return constraint;
    }
  }

  /**
   * Answers as if the Household's coordination row had vanished while its foreign key still
   * resolves.
   */
  private static final class GuardlessUserAccountRepository extends FakeUserAccountRepository {

    @Override
    public Optional<HouseholdRole> roleForNewAccount(
        UUID householdId, HouseholdRole requestedRole) {
      return Optional.empty();
    }
  }

  /** Fails the Account write the way a deferred constraint trigger fails at commit. */
  private static final class ConstraintViolatingUserAccountRepository
      extends FakeUserAccountRepository {

    private final String constraint;

    private ConstraintViolatingUserAccountRepository(String constraint) {
      this.constraint = constraint;
    }

    @Override
    public <S extends UserAccount> S saveAndFlush(S entity) {
      throw new DataIntegrityViolationException(
          "could not execute statement",
          new ConstraintViolationException(
              "violates " + constraint, new SQLException("23514"), constraint));
    }
  }

  @Test
  @DisplayName("Should journal no attempt when the invitation code is malformed")
  void shouldJournalNoAttemptWhenInvitationCodeIsMalformed() {
    assertThatThrownBy(() -> lookup("not-even-a-code"))
        .isInstanceOf(InvalidOneTimeCodeException.class);

    assertThat(credentialAttempts.attempts()).isEmpty();
  }
}
