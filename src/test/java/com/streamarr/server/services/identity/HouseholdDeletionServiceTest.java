package com.streamarr.server.services.identity;

import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAccountInvitationRepository;
import com.streamarr.server.fakes.FakeAuthSessionRepository;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeDeviceRegistrationRepository;
import com.streamarr.server.fakes.FakeHouseholdRepository;
import com.streamarr.server.fakes.FakePasswordResetCodeRepository;
import com.streamarr.server.fakes.FakeProfileHouseholdShareRepository;
import com.streamarr.server.fakes.FakeProfileManagerInvitationRepository;
import com.streamarr.server.fakes.FakeProfileManagerRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeSecurityAuditEventRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeShareCodeRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.PaginationFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.DeviceRegistrationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerLifecycle;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteEmptyHouseholdCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdPreservingPersonalProfileCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.TransferLastAccountAndDeleteHouseholdCommand;
import com.streamarr.server.services.mutation.ConstraintViolationTranslator;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;

/**
 * Household deletion over fakes: every other Account must already be gone, the explicit action
 * disposes of the final Account when one remains, and nothing — visit, registration, credential, or
 * resident Profile — outlives the Household.
 */
@Tag("UnitTest")
@DisplayName("Household Deletion Service Tests")
class HouseholdDeletionServiceTest {

  private static final Instant NOW = Instant.parse("2026-08-15T12:00:00Z");

  private final FakeProfileHouseholdShareRepository shares =
      new FakeProfileHouseholdShareRepository();

  private final CapturingEventPublisher shareEvents = new CapturingEventPublisher();
  private final FakeProfileRepository profiles = new FakeProfileRepository(shares);
  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository(shares);
  private final FakeHouseholdRepository households = new FakeHouseholdRepository();
  private final FakeProfileManagerRepository managers = new FakeProfileManagerRepository();
  private final CapturingEventPublisher managerEvents = new CapturingEventPublisher();
  private final FakeProfileManagerInvitationRepository managerInvitations =
      new FakeProfileManagerInvitationRepository();
  private final FakeAccountInvitationRepository accountInvitations =
      new FakeAccountInvitationRepository();
  private final FakePasswordResetCodeRepository passwordResetCodes =
      new FakePasswordResetCodeRepository();
  private final FakeAuthSessionRepository sessions = new FakeAuthSessionRepository();
  private final FakeDeviceRegistrationRepository registrations =
      new FakeDeviceRegistrationRepository();
  private final FakeSecurityAuditEventRepository audit = new FakeSecurityAuditEventRepository();
  private final FakeSessionProgressRepository progress = new FakeSessionProgressRepository();
  private final FakeAuthorizationService authorization =
      new FakeAuthorizationService(AuthenticatedIdentityFixture.accountScopedBuilder().build());

  private final HouseholdDeletionService service = serviceUsing(accounts);

  private Household doomed;
  private Household refuge;
  private UserAccount refugeAnchor;

  @BeforeEach
  void setUp() {
    doomed = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    refuge = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    refugeAnchor = residentOf(refuge, HouseholdRole.ADMIN);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "\t\n"})
  @DisplayName("Should preserve the Household when the deletion reason is missing")
  void shouldPreserveHouseholdWhenDeletionReasonIsMissing(String reason) {
    assertThat(deleteEmptyHousehold(reason))
        .isEqualTo(Outcome.rejected(new HouseholdDeletionRejections.ReasonRequired()));
    assertThat(households.findById(doomed.getId())).isPresent();
    assertThat(audit.entries()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(DeletionAction.class)
  @DisplayName("Should preserve all residents when more than one Account remains")
  void shouldPreserveAllResidentsWhenMoreThanOneAccountRemains(DeletionAction action) {
    var first = residentOf(doomed, HouseholdRole.ADMIN);
    var second = residentOf(doomed, HouseholdRole.MEMBER);
    assertThat(attempt(action))
        .isEqualTo(Outcome.rejected(new HouseholdDeletionRejections.AccountsRemain()));
    assertThat(accounts.findByHouseholdId(doomed.getId()))
        .extracting(UserAccount::getId)
        .containsExactlyInAnyOrder(first.getId(), second.getId());
    assertThat(households.findById(doomed.getId())).isPresent();
    assertThat(audit.entries()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(value = DeletionAction.class, names = "EMPTY", mode = EnumSource.Mode.EXCLUDE)
  @DisplayName("Should reject a final-Account disposition when its source has no Account")
  void shouldRejectFinalAccountDispositionWhenSourceHasNoAccount(DeletionAction action) {
    assertThat(attempt(action))
        .isEqualTo(Outcome.rejected(new HouseholdDeletionRejections.LastAccountNotFound()));
    assertThat(households.findById(doomed.getId())).isPresent();
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName("Should fail closed when the deletion decision is unavailable")
  void shouldFailClosedWhenDeletionDecisionIsUnavailable() {
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.DeleteHousehold
            ? new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE)
            : new Decision.Allowed<>(AuthorizationUnit.INSTANCE));
    assertThatThrownBy(() -> deleteEmptyHousehold("closing"))
        .isInstanceOf(AuthorizationUnavailableException.class);
    assertThat(households.findById(doomed.getId())).isPresent();
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName("Should return no preview when an authorized Household does not exist")
  void shouldReturnNoPreviewWhenAuthorizedHouseholdDoesNotExist() {
    assertThat(service.deletionPreview(identity(), UUID.randomUUID())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should allow a corrected disposition when the first attempt leaves an Account behind")
  void shouldAllowCorrectedDispositionWhenFirstAttemptLeavesAccountBehind() {
    residentOf(doomed, HouseholdRole.ADMIN);
    assertThat(deleteEmptyHousehold("closing"))
        .isEqualTo(Outcome.rejected(new HouseholdDeletionRejections.AccountsRemain()));
    assertThat(audit.entries()).isEmpty();

    assertThat(deleteLastAccountAndHousehold("closing"))
        .isEqualTo(Outcome.accepted(doomed.getId()));
    assertThat(households.findById(doomed.getId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should require reauthentication when deletion authorization requests a fresh ceremony")
  void shouldRequireReauthenticationWhenDeletionAuthorizationRequestsFreshCeremony() {
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.DeleteHousehold
            ? new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED)
            : new Decision.Allowed<>(AuthorizationUnit.INSTANCE));
    assertThat(rejectionOf(deleteEmptyHousehold("dispute")))
        .isInstanceOf(HouseholdDeletionRejections.ReauthenticationRequired.class);
  }

  @Test
  @DisplayName("Should reject empty-Household deletion when one Account remains")
  void shouldRejectEmptyHouseholdDeletionWhenOneAccountRemains() {
    var single = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    residentOf(single, HouseholdRole.ADMIN);
    assertThat(
            rejectionOf(
                service.deleteEmptyHousehold(
                    identity(),
                    DeleteEmptyHouseholdCommand.builder()
                        .householdId(single.getId())
                        .reason("closing")
                        .build())))
        .isInstanceOf(HouseholdDeletionRejections.AccountsRemain.class);
  }

  @Test
  @DisplayName("Should report Household not found when the authorized Household does not exist")
  void shouldReportHouseholdNotFoundWhenAuthorizedHouseholdDoesNotExist() {
    var missing = UUID.randomUUID();

    var outcome =
        service.deleteEmptyHousehold(
            identity(),
            DeleteEmptyHouseholdCommand.builder().householdId(missing).reason("closing").build());

    assertThat(rejectionOf(outcome)).isEqualTo(new HouseholdDeletionRejections.HouseholdNotFound());
  }

  @Test
  @DisplayName("Should throw access denied when policy denies a visible Household deletion")
  void shouldThrowAccessDeniedWhenPolicyDeniesVisibleHouseholdDeletion() {
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.ViewHouseholdAdministration
            ? new Decision.Allowed<>(AuthorizationUnit.INSTANCE)
            : new Decision.Denied<>(Decision.DenialReason.POLICY));

    assertThatThrownBy(() -> deleteEmptyHousehold("closing"))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should hide Household existence when policy denies an invisible Household deletion")
  void shouldHideHouseholdExistenceWhenPolicyDeniesInvisibleHouseholdDeletion() {
    authorization.denyAll();

    assertThat(rejectionOf(deleteEmptyHousehold("closing")))
        .isEqualTo(new HouseholdDeletionRejections.HouseholdNotFound());
  }

  @Test
  @DisplayName("Should reject the source Household when transfer names it as the destination")
  void shouldRejectSourceHouseholdWhenTransferNamesItAsDestination() {
    residentOf(doomed, HouseholdRole.ADMIN);

    var outcome = transferLastAccountAndDeleteHousehold("closing", doomed.getId());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new HouseholdDeletionRejections.DestinationNotFound());
  }

  @Test
  @DisplayName("Should reject a missing Household when transfer names it as the destination")
  void shouldRejectMissingHouseholdWhenTransferNamesItAsDestination() {
    residentOf(doomed, HouseholdRole.ADMIN);

    var outcome = transferLastAccountAndDeleteHousehold("closing", UUID.randomUUID());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new HouseholdDeletionRejections.DestinationNotFound());
  }

  @Test
  @DisplayName("Should return a receipt and record the actor when deleting an empty Household")
  void shouldReturnReceiptAndRecordActorWhenDeletingEmptyHousehold() {
    assertThat(deleteEmptyHousehold("closing shop")).isEqualTo(Outcome.accepted(doomed.getId()));

    assertThat(households.findById(doomed.getId())).isEmpty();
    assertThat(households.findById(refuge.getId())).isPresent();
    assertThat(audit.entries())
        .containsExactly(
            SecurityAuditEntry.builder()
                .operation("deleteEmptyHousehold")
                .actorAccountId(identity().accountId())
                .reason("closing shop")
                .resource("householdId", doomed.getId())
                .build());
  }

  @Test
  @DisplayName("Should announce every share into the Household when deleting it")
  void shouldAnnounceEveryShareIntoTheHouseholdWhenDeletingIt() {
    var visit = shares.share(UUID.randomUUID(), doomed.getId(), false);
    var declined =
        shares.save(
            ProfileHouseholdShare.builder()
                .profileId(UUID.randomUUID())
                .householdId(doomed.getId())
                .status(ProfileShareStatus.DECLINED)
                .build());

    deleteEmptyHousehold("closing shop");

    assertThat(shareEvents.getEventsOfType(ProfileShareChangedEvent.class))
        .extracting(ProfileShareChangedEvent::share)
        .contains(ChangedShare.of(visit), ChangedShare.of(declined));
  }

  @Test
  @DisplayName("Should announce each share request to the Household as withdrawn when deleting it")
  void shouldAnnounceEachShareRequestToTheHouseholdAsWithdrawnWhenDeletingIt() {
    var shareRequest =
        shares.save(
            ProfileHouseholdShare.builder()
                .profileId(UUID.randomUUID())
                .householdId(doomed.getId())
                .status(ProfileShareStatus.PENDING)
                .expiresAt(NOW.plusSeconds(3600))
                .build());

    deleteEmptyHousehold("closing shop");

    // The share request is withdrawn before it is deleted with the Household, so that is how it
    // ends.
    assertThat(shareEvents.getEventsOfType(ProfileShareChangedEvent.class))
        .filteredOn(ProfileShareChangedEvent::stoppedBeingLive)
        .extracting(ProfileShareChangedEvent::share)
        .containsExactly(
            ChangedShare.builder()
                .shareId(shareRequest.getId())
                .profileId(shareRequest.getProfileId())
                .householdId(doomed.getId())
                .status(ProfileShareStatus.INVALIDATED)
                .expiresAt(Optional.of(NOW.plusSeconds(3600)))
                .build());
  }

  @Test
  @DisplayName(
      "Should transfer the final Account with its Personal Profile when transfer-and-delete is"
          + " requested")
  void shouldTransferFinalAccountWithPersonalProfileWhenTransferAndDeleteIsRequested() {
    var lastResident = residentOf(doomed, HouseholdRole.ADMIN);

    var outcome = transferLastAccountAndDeleteHousehold("closing", refuge.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(households.findById(doomed.getId())).isEmpty();
    var moved = accounts.findById(lastResident.getId()).orElseThrow();
    assertThat(moved.getHouseholdId()).isEqualTo(refuge.getId());
    assertThat(profiles.findById(moved.getPersonalProfileId()).orElseThrow().getHouseholdId())
        .isEqualTo(refuge.getId());
  }

  @Test
  @DisplayName("Should reject a missing replacement manager when the final Profile is kept")
  void shouldRejectMissingReplacementManagerWhenFinalProfileIsKept() {
    residentOf(doomed, HouseholdRole.ADMIN);

    var outcome =
        service.deleteLastAccountAndHouseholdPreservingPersonalProfile(
            identity(),
            preservationCommand().replacementManagerAccountId(UUID.randomUUID()).build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new HouseholdDeletionRejections.ReplacementManagerNotFound());
  }

  @Test
  @DisplayName(
      "Should reject a replacement manager when the Account lives outside the destination Household")
  void shouldRejectReplacementManagerWhenAccountLivesOutsideDestinationHousehold() {
    residentOf(doomed, HouseholdRole.ADMIN);
    var elsewhere = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var outsideManager = residentOf(elsewhere, HouseholdRole.ADMIN);

    var outcome =
        service.deleteLastAccountAndHouseholdPreservingPersonalProfile(
            identity(),
            preservationCommand().replacementManagerAccountId(outsideManager.getId()).build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new HouseholdDeletionRejections.ReplacementManagerNotEligible());
  }

  @Test
  @DisplayName("Should reject a replacement manager when its Personal Profile is restricted")
  void shouldRejectReplacementManagerWhenPersonalProfileIsRestricted() {
    residentOf(doomed, HouseholdRole.ADMIN);
    var restricted = profiles.findById(refugeAnchor.getPersonalProfileId()).orElseThrow();
    restricted.setMaximumAllowedRatingAge(12);
    profiles.save(restricted);

    var outcome =
        service.deleteLastAccountAndHouseholdPreservingPersonalProfile(
            identity(), preservationCommand().build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new HouseholdDeletionRejections.ReplacementManagerNotEligible());
  }

  @Test
  @DisplayName(
      "Should preserve the final Account's Profile behind the destination anchor when requested")
  void shouldPreserveFinalAccountProfileBehindDestinationAnchorWhenRequested() {
    var lastResident = residentOf(doomed, HouseholdRole.ADMIN);
    var outcome =
        service.deleteLastAccountAndHouseholdPreservingPersonalProfile(
            identity(), preservationCommand().build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(accounts.findById(lastResident.getId())).isEmpty();
    var preserved = profiles.findById(lastResident.getPersonalProfileId()).orElseThrow();
    assertThat(preserved.getHouseholdId()).isEqualTo(refuge.getId());
    assertThat(managers.existsByAccountIdAndProfileId(refugeAnchor.getId(), preserved.getId()))
        .isTrue();
    assertThat(households.findById(doomed.getId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce an earlier share into the destination when the final Account's Profile is"
          + " kept there")
  void shouldAnnounceEarlierShareIntoDestinationWhenFinalAccountsProfileIsKeptThere() {
    var lastResident = residentOf(doomed, HouseholdRole.ADMIN);
    // Nothing writes the declined share request, yet the Profile stops being a visiting Profile
    // there.
    var declinedShareRequest =
        shares.save(
            ProfileHouseholdShare.builder()
                .profileId(lastResident.getPersonalProfileId())
                .householdId(refuge.getId())
                .status(ProfileShareStatus.DECLINED)
                .build());

    assertThat(
            service.deleteLastAccountAndHouseholdPreservingPersonalProfile(
                identity(), preservationCommand().build()))
        .isInstanceOf(Outcome.Accepted.class);

    assertThat(shareEvents.getEventsOfType(ProfileShareChangedEvent.class))
        .extracting(ProfileShareChangedEvent::share)
        .contains(ChangedShare.of(declinedShareRequest));
  }

  @Test
  @DisplayName("Should report deletion impact when the caller may view the Household")
  void shouldReportDeletionImpactWhenCallerMayViewHousehold() {
    residentOf(doomed, HouseholdRole.ADMIN);
    var unlinked =
        profiles.save(
            ProfileFixture.defaultProfileBuilder()
                .householdId(doomed.getId())
                .name("Unlinked")
                .build());
    shares.share(refugeAnchor.getPersonalProfileId(), doomed.getId(), false);

    var preview = service.deletionPreview(identity(), doomed.getId()).orElseThrow();

    assertThat(preview.accountCount()).isEqualTo(1);
    assertThat(preview.unlinkedProfiles())
        .containsExactly(
            new HouseholdDeletionService.DoomedProfileDetails(unlinked.getId(), "Unlinked"));
    assertThat(preview.visitingProfileCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count no visiting Profile when only the Household's own Profiles are available there")
  void shouldCountNoVisitingProfileWhenOnlyTheHouseholdsOwnProfilesAreAvailableThere() {
    residentOf(doomed, HouseholdRole.ADMIN);
    var unlinked =
        profiles.save(ProfileFixture.kidProfileBuilder().householdId(doomed.getId()).build());
    shares.share(unlinked.getId(), doomed.getId(), false);

    var preview = service.deletionPreview(identity(), doomed.getId()).orElseThrow();

    assertThat(preview.unlinkedProfiles())
        .extracting(HouseholdDeletionService.DoomedProfileDetails::id)
        .containsExactly(unlinked.getId());
    assertThat(preview.visitingProfileCount()).isZero();
  }

  @Test
  @DisplayName("Should hide the deletion preview when the caller only administers the Household")
  void shouldHideDeletionPreviewWhenCallerOnlyAdministersHousehold() {
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.ViewHouseholdAdministration
            ? new Decision.Allowed<>(AuthorizationUnit.INSTANCE)
            : new Decision.Denied<>(Decision.DenialReason.POLICY));

    assertThat(service.deletionPreview(identity(), doomed.getId())).isEmpty();
  }

  @Test
  @DisplayName("Should return audit entries when the caller may view the security audit")
  void shouldReturnAuditEntriesWhenCallerMayViewSecurityAudit() {
    var actorId = identity().accountId();
    audit.append(
        SecurityAuditEntry.builder()
            .operation("somethingAudited")
            .actorAccountId(actorId)
            .reason("because")
            .resource("householdId", doomed.getId())
            .build());
    assertThat(service.securityAuditEvents(identity(), PaginationFixture.firstRows(10)).rows())
        .singleElement()
        .satisfies(item -> {
          var event = item.item();
          assertThat(event.operation()).isEqualTo("somethingAudited");
          assertThat(event.actorAccountId()).isEqualTo(actorId);
          assertThat(event.reason()).isEqualTo("because");
          assertThat(event.outcome()).isEqualTo("SUCCESS");
          assertThat(event.resources()).contains(doomed.getId().toString());
          assertThat(event.occurredAt()).isNotNull();
        });
  }

  @Test
  @DisplayName("Should return only the requested Profile's activity when the caller may view it")
  void shouldReturnOnlyTheRequestedProfilesActivityWhenTheCallerMayViewIt() {
    var profileId = profiles.save(ProfileFixture.defaultProfileBuilder().build()).getId();
    var older = progress.save(progressFor(profileId));
    var newer = progress.save(progressFor(profileId));
    var otherProfileActivity = progress.save(progressFor(UUID.randomUUID()));
    AuditFieldSetter.setLastModifiedOn(older, Instant.parse("2026-08-01T00:00:00Z"));
    AuditFieldSetter.setLastModifiedOn(newer, Instant.parse("2026-08-02T00:00:00Z"));
    AuditFieldSetter.setLastModifiedOn(otherProfileActivity, Instant.parse("2026-08-03T00:00:00Z"));

    assertThat(service.profileActivity(identity(), profileId, firstRows(10)).rows())
        .extracting(row -> row.item().getId())
        .containsExactly(newer.getId(), older.getId());
  }

  @Test
  @DisplayName("Should hide Profile activity when the caller may not view the Profile")
  void shouldHideProfileActivityWhenCallerMayNotViewProfile() {
    var profileId = profiles.save(ProfileFixture.defaultProfileBuilder().build()).getId();
    progress.save(progressFor(profileId));
    authorization.denyAll();

    var page = service.profileActivity(identity(), profileId, firstRows(10));

    assertThat(page.rows()).isEmpty();
    assertThat(page.hasNextPage()).isFalse();
  }

  @Test
  @DisplayName("Should forbid the security audit when the caller may not view it")
  void shouldForbidSecurityAuditWhenCallerMayNotViewIt() {
    authorization.denyAll();
    var identity = identity();
    var request = PaginationFixture.firstRows(10);

    assertThatThrownBy(() -> service.securityAuditEvents(identity, request))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should fail closed when deletion preview authorization is unavailable")
  void shouldFailClosedWhenDeletionPreviewAuthorizationIsUnavailable() {
    authorization.failWith(Decision.FailureCause.ENGINE_FAILURE);
    var identity = identity();
    var householdId = doomed.getId();

    assertThatThrownBy(() -> service.deletionPreview(identity, householdId))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName("Should fail closed when Profile activity authorization is unavailable")
  void shouldFailClosedWhenProfileActivityAuthorizationIsUnavailable() {
    authorization.failWith(Decision.FailureCause.ENGINE_FAILURE);
    var identity = identity();
    var profileId = profiles.save(ProfileFixture.defaultProfileBuilder().build()).getId();
    var request = firstRows(10);

    assertThatThrownBy(() -> service.profileActivity(identity, profileId, request))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName("Should fail closed when deletion visibility authorization is unavailable")
  void shouldFailClosedWhenDeletionVisibilityAuthorizationIsUnavailable() {
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.DeleteHousehold
            ? new Decision.Denied<>(Decision.DenialReason.POLICY)
            : new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));

    assertThatThrownBy(() -> deleteEmptyHousehold("closing"))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName("Should fail closed when security-audit authorization is unavailable")
  void shouldFailClosedWhenSecurityAuditAuthorizationIsUnavailable() {
    authorization.failWith(Decision.FailureCause.ENGINE_FAILURE);
    var identity = identity();
    var request = PaginationFixture.firstRows(10);

    assertThatThrownBy(() -> service.securityAuditEvents(identity, request))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  private Outcome<UUID, HouseholdDeletionRejections.Delete> deleteEmptyHousehold(String reason) {
    return service.deleteEmptyHousehold(
        identity(),
        DeleteEmptyHouseholdCommand.builder().householdId(doomed.getId()).reason(reason).build());
  }

  private Outcome<UUID, HouseholdDeletionRejections.Delete> transferLastAccountAndDeleteHousehold(
      String reason, UUID destinationHouseholdId) {
    return service.transferLastAccountAndDeleteHousehold(
        identity(),
        TransferLastAccountAndDeleteHouseholdCommand.builder()
            .householdId(doomed.getId())
            .destinationHouseholdId(destinationHouseholdId)
            .reason(reason)
            .build());
  }

  private Outcome<UUID, HouseholdDeletionRejections.Delete> deleteLastAccountAndHousehold(
      String reason) {
    return service.deleteLastAccountAndHousehold(
        identity(),
        DeleteLastAccountAndHouseholdCommand.builder()
            .householdId(doomed.getId())
            .reason(reason)
            .build());
  }

  private DeleteLastAccountAndHouseholdPreservingPersonalProfileCommand
          .DeleteLastAccountAndHouseholdPreservingPersonalProfileCommandBuilder
      preservationCommand() {
    return DeleteLastAccountAndHouseholdPreservingPersonalProfileCommand.builder()
        .householdId(doomed.getId())
        .destinationHouseholdId(refuge.getId())
        .replacementManagerAccountId(refugeAnchor.getId())
        .reason("closing");
  }

  private Outcome<UUID, HouseholdDeletionRejections.Delete> attempt(DeletionAction action) {
    return switch (action) {
      case EMPTY -> deleteEmptyHousehold("closing");
      case TRANSFER -> transferLastAccountAndDeleteHousehold("closing", refuge.getId());
      case DELETE -> deleteLastAccountAndHousehold("closing");
      case PRESERVE ->
          service.deleteLastAccountAndHouseholdPreservingPersonalProfile(
              identity(), preservationCommand().build());
    };
  }

  private enum DeletionAction {
    EMPTY,
    TRANSFER,
    DELETE,
    PRESERVE
  }

  private UserAccount residentOf(Household household, HouseholdRole role) {
    var account =
        accounts.save(
            AccountFixture.defaultAccountBuilder()
                .householdId(household.getId())
                .householdRole(role)
                .build());
    profiles.save(
        ProfileFixture.defaultProfileBuilder()
            .id(account.getPersonalProfileId())
            .householdId(household.getId())
            .name("Resident " + account.getId())
            .build());
    shares.share(account.getPersonalProfileId(), household.getId(), true);
    return account;
  }

  private SessionProgress progressFor(UUID profileId) {
    return SessionProgress.builder()
        .sessionId(UUID.randomUUID())
        .profileId(profileId)
        .mediaFileId(UUID.randomUUID())
        .positionSeconds(60)
        .percentComplete(10.0)
        .durationSeconds(600)
        .build();
  }

  private HouseholdDeletionService serviceUsing(FakeUserAccountRepository accountRepository) {
    var registrationLifecycle = new DeviceRegistrationLifecycle(registrations, sessions);
    return new HouseholdDeletionService(
        authorization,
        new AccountRemoval(
            accountRepository,
            profiles,
            shares,
            new ProfileShareLifecycle(shares, shareEvents),
            new NotificationDismissals(shares, managerInvitations, shareEvents),
            new ProfileManagerLifecycle(managers, managerEvents),
            new ProfileManagerInvitationLifecycle(
                managerInvitations, new CapturingEventPublisher()),
            accountInvitations,
            passwordResetCodes,
            sessions,
            registrationLifecycle,
            Clock.fixed(NOW, ZoneOffset.UTC),
            new ShareCodeIssuerAuthority(
                new FakeShareCodeRepository(), accountRepository, authorization)),
        households,
        accountRepository,
        profiles,
        shares,
        new ProfileShareLifecycle(shares, shareEvents),
        new NotificationDismissals(shares, managerInvitations, shareEvents),
        sessions,
        registrationLifecycle,
        accountInvitations,
        audit,
        new SecurityAuditList(audit),
        new ProfileActivityList(progress),
        new MutationTransactions(new FakeTransactionManager(), new ConstraintViolationTranslator()),
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private AuthenticatedIdentity identity() {
    return authorization.currentIdentity();
  }

  private static Object rejectionOf(Outcome<?, ?> outcome) {
    return switch (outcome) {
      case Outcome.Rejected<?, ?>(var rejections) -> rejections.getFirst();
      case Outcome.Accepted<?, ?> accepted ->
          throw new AssertionError("expected a rejection but got " + accepted);
    };
  }
}
