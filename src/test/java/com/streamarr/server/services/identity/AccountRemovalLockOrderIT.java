package com.streamarr.server.services.identity;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.AccountInvitation;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.DeviceRegistration;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguageOverrideChange;
import com.streamarr.server.domain.language.OverrideFieldChange;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.ProfileAccessDeniedException;
import com.streamarr.server.fixtures.AccountInvitationFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.DeviceRegistrationRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.identity.AccountLifecycleService.AdministrativelyDeleteAccountCommand;
import com.streamarr.server.services.identity.AccountLifecycleService.ProfileCleanup;
import com.streamarr.server.services.identity.AccountLifecycleService.TransferAccountCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteEmptyHouseholdCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdPreservingPersonalProfileCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.TransferLastAccountAndDeleteHouseholdCommand;
import com.streamarr.server.services.language.LanguagePreferenceService;
import com.streamarr.server.services.language.SetLanguageOverrideCommand;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.WriterRace;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;

/** Account deletion and transfer against each other and against the writers of a session. */
@Tag("IntegrationTest")
@DisplayName("Account Removal Lock Order Integration Tests")
class AccountRemovalLockOrderIT extends AbstractIntegrationTest {

  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private HouseholdDeletionService householdDeletion;
  @Autowired private SessionContextService sessionContext;
  @Autowired private LanguagePreferenceService languagePreferences;
  @Autowired private DeviceAdministrationService deviceAdministration;
  @Autowired private ProfileSharingService profileSharing;
  @Autowired private HouseholdRepository households;
  @Autowired private AuthSessionRepository sessions;
  @Autowired private UserAccountRepository accounts;
  @Autowired private ProfileRepository profiles;
  @Autowired private ProfileManagerRepository managers;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private AccountInvitationRepository invitations;
  @Autowired private DeviceRegistrationRepository registrations;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;

  private TestIdentity administrator;
  private TestIdentity resident;
  private TestIdentity leaver;

  @BeforeEach
  void createHouseholds() {
    administrator = authTestSupport.createAdminIdentity();
    resident = authTestSupport.createIdentity();
    leaver = authTestSupport.createHouseholdMemberIdentity(resident);
  }

  @AfterEach
  void deleteHouseholds() {
    invitations.deleteAll(
        invitations.findAll().stream()
            .filter(
                invitation -> resident.household().getName().equals(invitation.getHouseholdName()))
            .toList());
    authTestSupport.deleteIdentity(resident);
    authTestSupport.deleteIdentity(administrator);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName("Should delete an Account when it selects its own Profile first")
  void shouldDeleteAccountWhenItSelectsItsOwnProfileFirst(Deletion deletion) throws Exception {
    var ended =
        race(
            guardOf(resident),
            () -> select(leaver, leaver.profile().getId()),
            deletionOf(leaver, deletion));

    ended.first().get();
    ended.second().get();
    assertDeleted(leaver, deletion);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName(
      "Should refuse an Account's selection of its own Profile when its deletion came first")
  void shouldRefuseAccountsSelectionOfItsOwnProfileWhenItsDeletionCameFirst(Deletion deletion)
      throws Exception {
    var managed = managementOfAnotherProfileBy(leaver);

    var ended =
        race(
            rowOf("profile_manager", managed.getId()),
            deletionOf(leaver, deletion),
            () -> select(leaver, leaver.profile().getId()));

    ended.first().get();
    assertDeleted(leaver, deletion);
    assertFailedWith(
        ended.second(),
        deletion == Deletion.ERASING_PROFILE
            ? ProfileAccessDeniedException.class
            : AuthenticationRequiredException.class);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName("Should delete an Account when a housemate selects its Profile again first")
  void shouldDeleteAccountWhenHousemateSelectsItsProfileAgainFirst(Deletion deletion)
      throws Exception {
    select(resident, leaver.profile().getId());

    var ended =
        race(
            guardOf(resident),
            () -> select(resident, leaver.profile().getId()),
            deletionOf(leaver, deletion));

    ended.first().get();
    ended.second().get();
    assertDeleted(leaver, deletion);
    assertThat(storedSessionOf(resident).getSelectedProfileId())
        .isEqualTo(deletion == Deletion.ERASING_PROFILE ? null : leaver.profile().getId());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName(
      "Should let a housemate select a kept Profile only when its Account's deletion came first")
  void shouldLetHousemateSelectOnlyKeptProfileWhenItsAccountsDeletionCameFirst(Deletion deletion)
      throws Exception {
    var managed = managementOfAnotherProfileBy(leaver);

    var ended =
        race(
            rowOf("profile_manager", managed.getId()),
            deletionOf(leaver, deletion),
            () -> select(resident, leaver.profile().getId()));

    ended.first().get();
    assertDeleted(leaver, deletion);
    if (deletion == Deletion.ERASING_PROFILE) {
      assertFailedWith(ended.second(), ProfileAccessDeniedException.class);
      return;
    }

    assertThat(ended.second().get()).isEqualTo(leaver.profile().getId());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName("Should delete an Account when it selects a housemate's Profile first")
  void shouldDeleteAccountWhenItSelectsHousematesProfileFirst(Deletion deletion) throws Exception {
    var ended =
        race(
            guardOf(resident),
            () -> select(leaver, resident.profile().getId()),
            deletionOf(leaver, deletion));

    ended.first().get();
    ended.second().get();
    assertDeleted(leaver, deletion);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SourceHouseholdAccess.class)
  @DisplayName("Should transfer an Account when it selects a housemate's Profile first")
  void shouldTransferAccountWhenItSelectsHousematesProfileFirst(SourceHouseholdAccess access)
      throws Exception {
    var ended =
        race(
            guardOf(resident),
            () -> select(leaver, resident.profile().getId()),
            transferOf(leaver, access));

    ended.first().get();
    ended.second().get();
    assertThat(storedAccountOf(leaver).getHouseholdId())
        .isEqualTo(administrator.household().getId());
    assertThat(storedSessionOf(leaver).getSelectedProfileId())
        .isEqualTo(access == SourceHouseholdAccess.END ? null : resident.profile().getId());
  }

  @Test
  @DisplayName(
      "Should refuse a selection in the old Household when the Account's transfer came first")
  void shouldRefuseSelectionInOldHouseholdWhenAccountsTransferCameFirst() throws Exception {
    var registration = registrationAuthorizedBy(leaver);
    try {
      var ended =
          race(
              rowOf("device_registration", registration.getId()),
              transferOf(leaver, SourceHouseholdAccess.END),
              () -> select(leaver, resident.profile().getId()));

      ended.first().get();
      assertFailedWith(ended.second(), ProfileAccessDeniedException.class);
      assertThat(storedSessionOf(leaver).getContextHouseholdId()).isNull();
    } finally {
      registrations.deleteById(registration.getId());
    }
  }

  @Test
  @DisplayName("Should transfer two Accounts when each has selected the other's Profile")
  void shouldTransferTwoAccountsWhenEachHasSelectedTheOthersProfile() throws Exception {
    var other = authTestSupport.createHouseholdMemberIdentity(resident);
    var otherDestination = authTestSupport.createIdentity();
    var sharedSessionIds = sessionsSelectingEachOthersProfile(leaver, other);
    var ownerFirst = ownerFirst(sharedSessionIds.get(1), leaver, other);
    try {
      // Without early locks, a transfer first reaches the sessions that selected its Profile.
      var ended =
          race(
              rowOf("auth_session", sharedSessionIds.get(1)),
              transferTo(administrator, ownerFirst.getLast()),
              transferTo(otherDestination, ownerFirst.getFirst()));

      ended.first().get();
      ended.second().get();
      assertThat(storedAccountOf(ownerFirst.getLast()).getHouseholdId())
          .isEqualTo(administrator.household().getId());
      assertThat(storedAccountOf(ownerFirst.getFirst()).getHouseholdId())
          .isEqualTo(otherDestination.household().getId());
      assertThat(sessions.findAllById(sharedSessionIds))
          .hasSize(3)
          .allSatisfy(session -> assertThat(session.getSelectedProfileId()).isNull());
    } finally {
      authTestSupport.deleteIdentity(otherDestination);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName("Should answer AccountNotFound to a transfer when the Account's deletion came first")
  void shouldAnswerAccountNotFoundToTransferWhenAccountsDeletionCameFirst(Deletion deletion)
      throws Exception {
    var invitation = invitationIssuedBy(leaver);

    var ended =
        race(
            rowOf("account_invitation", invitation.getId()),
            deletionOf(leaver, deletion),
            () -> tryTransfer(leaver, administrator));

    ended.first().get();
    assertDeleted(leaver, deletion);
    assertThat(rejectionOf(ended.second().get()))
        .isInstanceOf(TransferRejections.AccountNotFound.class);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName("Should answer AccountNotFound to a deletion when the Account's transfer came first")
  void shouldAnswerAccountNotFoundToDeletionWhenAccountsTransferCameFirst(Deletion deletion)
      throws Exception {
    var ended =
        race(
            rowOf("profile_household_share", homeShareOf(leaver).getId()),
            transferOf(leaver, SourceHouseholdAccess.END),
            () -> tryDelete(leaver, deletion));

    ended.first().get();
    assertThat(rejectionOf(ended.second().get()))
        .isInstanceOf(TransferRejections.AccountNotFound.class);
    assertThat(storedAccountOf(leaver).getHouseholdId())
        .isEqualTo(administrator.household().getId());
  }

  @Test
  @DisplayName("Should delete two Accounts when each has selected the other's Profile")
  void shouldDeleteTwoAccountsWhenEachHasSelectedTheOthersProfile() throws Exception {
    var other = authTestSupport.createHouseholdMemberIdentity(resident);
    var sharedSessionIds = sessionsSelectingEachOthersProfile(leaver, other);
    var ownerFirst = ownerFirst(sharedSessionIds.get(1), leaver, other);

    // Without early locks, a deletion first reaches the sessions of its own Account.
    var ended =
        race(
            rowOf("auth_session", sharedSessionIds.get(1)),
            deletionOf(ownerFirst.getFirst(), Deletion.ERASING_PROFILE),
            deletionOf(ownerFirst.getLast(), Deletion.ERASING_PROFILE));

    ended.first().get();
    ended.second().get();
    assertDeleted(leaver, Deletion.ERASING_PROFILE);
    assertDeleted(other, Deletion.ERASING_PROFILE);
  }

  @Test
  @DisplayName(
      "Should answer ReplacementManagerNotFound when two deletions name each other's Account as"
          + " replacement manager")
  void shouldAnswerReplacementManagerNotFoundWhenTwoDeletionsNameEachOthersAccount()
      throws Exception {
    var other = authTestSupport.createHouseholdMemberIdentity(resident);

    var ended =
        race(
            rowOf("profile_household_share", homeShareOf(leaver).getId()),
            () -> tryDelete(leaver, other),
            () -> tryDelete(other, leaver));

    assertThat(accepted(ended.first().get())).isEqualTo(leaver.account().getId());
    assertThat(rejectionOf(ended.second().get()))
        .isInstanceOf(TransferRejections.ReplacementManagerNotFound.class);
    assertThat(accounts.findById(other.account().getId())).isPresent();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(HouseholdClosing.class)
  @DisplayName("Should delete a Household when its last Account selects a Profile first")
  void shouldDeleteHouseholdWhenItsLastAccountSelectsProfileFirst(HouseholdClosing closing)
      throws Exception {
    var last = authTestSupport.createIdentity();
    try {
      var ended =
          race(guardOf(last), () -> select(last, last.profile().getId()), closingOf(last, closing));

      ended.first().get();
      assertThat(accepted(ended.second().get())).isEqualTo(last.household().getId());
    } finally {
      authTestSupport.deleteIdentity(last);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(HouseholdClosing.class)
  @DisplayName("Should refuse a selection when the deletion of its Household came first")
  void shouldRefuseSelectionWhenDeletionOfItsHouseholdCameFirst(HouseholdClosing closing)
      throws Exception {
    var last = authTestSupport.createIdentity();
    var registration = registrationAuthorizedBy(last);
    var held =
        closing == HouseholdClosing.TRANSFERRING_ACCOUNT
            ? rowOf("device_registration", registration.getId())
            : rowOf("account_invitation", invitationIssuedBy(last).getId());
    try {
      var ended = race(held, closingOf(last, closing), () -> select(last, last.profile().getId()));

      assertThat(accepted(ended.first().get())).isEqualTo(last.household().getId());
      assertFailedWith(ended.second(), ProfileAccessDeniedException.class);
    } finally {
      registrations.deleteById(registration.getId());
      authTestSupport.deleteIdentity(last);
    }
  }

  @Test
  @DisplayName(
      "Should delete a Household and keep its Profile when a visitor selects that Profile first")
  void shouldDeleteHouseholdAndKeepItsProfileWhenVisitorSelectsThatProfileFirst() throws Exception {
    var last = authTestSupport.createIdentity();
    visit(leaver.profile().getId(), last.household().getId());
    var visitor =
        authTestSupport.signInAgain(leaver.toBuilder().household(last.household()).build());
    try {
      var ended =
          race(
              guardOf(last),
              () -> select(visitor, last.profile().getId()),
              closingOf(last, HouseholdClosing.KEEPING_PROFILE));

      ended.first().get();
      assertThat(accepted(ended.second().get())).isEqualTo(last.household().getId());
      assertThat(storedSessionOf(visitor).getContextHouseholdId()).isNull();
    } finally {
      authTestSupport.deleteIdentity(last);
    }
  }

  @Test
  @DisplayName(
      "Should refuse a visitor's selection of a kept Profile when its Household's deletion came"
          + " first")
  void shouldRefuseVisitorsSelectionOfKeptProfileWhenItsHouseholdsDeletionCameFirst()
      throws Exception {
    var last = authTestSupport.createIdentity();
    visit(leaver.profile().getId(), last.household().getId());
    var visitor =
        authTestSupport.signInAgain(leaver.toBuilder().household(last.household()).build());
    try {
      var ended =
          race(
              guardOf(last),
              closingOf(last, HouseholdClosing.KEEPING_PROFILE),
              () -> select(visitor, last.profile().getId()));

      assertThat(accepted(ended.first().get())).isEqualTo(last.household().getId());
      assertFailedWith(ended.second(), ProfileAccessDeniedException.class);
    } finally {
      authTestSupport.deleteIdentity(last);
    }
  }

  @Test
  @DisplayName(
      "Should revoke a visitor's Device when the deletion of a Household that keeps its Profile"
          + " came first")
  void shouldRevokeVisitorsDeviceWhenDeletionOfHouseholdThatKeepsItsProfileCameFirst()
      throws Exception {
    var last = authTestSupport.createIdentity();
    var device = deviceOfVisitor(leaver, last.household(), last.profile().getId());
    var identity = authTestSupport.freshIdentityOf(administrator);
    try {
      var ended =
          raceBuilder(
                  guardOf(last),
                  closingOf(last, HouseholdClosing.KEEPING_PROFILE),
                  () ->
                      accepted(
                          deviceAdministration.revokeDeviceRegistration(identity, device.getId())))
              .secondFinishesWithoutWaiting(true)
              .build()
              .run();

      assertThat(ended.second().get()).isEqualTo(device.getId());
      assertThat(accepted(ended.first().get())).isEqualTo(last.household().getId());
    } finally {
      registrations.deleteById(device.getId());
      authTestSupport.deleteIdentity(last);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SourceHouseholdAccess.class)
  @DisplayName(
      "Should transfer an Account when the deletion of an empty Household that it visits came"
          + " first")
  void shouldTransferAccountWhenDeletionOfEmptyHouseholdThatItVisitsCameFirst(
      SourceHouseholdAccess access) throws Exception {
    var visited = households.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var device = deviceOfVisitor(leaver, visited, leaver.profile().getId());
    authTestSupport.signInAgain(leaver.toBuilder().household(visited).build());
    var invitation = invitationTo(visited, administrator);
    try {
      var ended =
          raceBuilder(
                  rowOf("account_invitation", invitation.getId()),
                  deletionOfEmpty(visited),
                  transferOf(leaver, access))
              .secondFinishesWithoutWaiting(true)
              .build()
              .run();

      assertThat(accepted(ended.first().get())).isEqualTo(visited.getId());
      assertThat(ended.second().get().getHouseholdId())
          .isEqualTo(administrator.household().getId());
    } finally {
      registrations.deleteById(device.getId());
      invitations.deleteById(invitation.getId());
    }
  }

  @Test
  @DisplayName(
      "Should transfer an Account that keeps its access when the end of another Profile's share"
          + " came first")
  void shouldTransferAccountThatKeepsItsAccessWhenEndOfAnotherProfilesShareCameFirst()
      throws Exception {
    var visitingProfileId = managementOfAnotherProfileBy(administrator).getProfileId();
    var share = visit(visitingProfileId, resident.household().getId());
    select(leaver, visitingProfileId);
    var hostIdentity = authTestSupport.identityOf(resident);

    var ended =
        raceBuilder(
                rowOf("auth_session", leaver.session().getId()),
                () -> accepted(profileSharing.endProfileShare(hostIdentity, share.getId())),
                transferOf(leaver, SourceHouseholdAccess.KEEP_AS_VISITOR))
            .secondFinishesWithoutWaiting(true)
            .build()
            .run();

    assertThat(ended.second().get().getHouseholdId()).isEqualTo(administrator.household().getId());
    assertThat(ended.first().get().getStatus()).isEqualTo(ProfileShareStatus.ENDED);
    assertThat(storedSessionOf(leaver).getSelectedProfileId()).isNull();
  }

  @Test
  @DisplayName(
      "Should save a language override when the Profile's Account transfers at the same time")
  void shouldSaveLanguageOverrideWhenProfilesAccountTransfersAtTheSameTime() throws Exception {
    var movie = savedMovie();

    var ended =
        race(
            rowOf("profile", leaver.profile().getId()),
            transferOf(leaver, SourceHouseholdAccess.KEEP_AS_VISITOR),
            () -> overrideAudioLanguage(leaver, movie));

    ended.first().get();
    assertThat(ended.second().get()).isEqualTo(movie.getId());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName(
      "Should delete an Account when its Profile saves a language override at the same time")
  void shouldDeleteAccountWhenItsProfileSavesLanguageOverrideAtTheSameTime(Deletion deletion)
      throws Exception {
    var movie = savedMovie();

    var ended =
        race(
            rowOf("profile", leaver.profile().getId()),
            deletionOf(leaver, deletion),
            () -> overrideAudioLanguage(leaver, movie));

    ended.first().get();
    assertDeleted(leaver, deletion);
    assertFailedWith(ended.second(), AccessDeniedException.class);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Deletion.class)
  @DisplayName("Should delete an Account when it revokes a Device first")
  void shouldDeleteAccountWhenItRevokesDeviceFirst(Deletion deletion) throws Exception {
    transactions.executeWithoutResult(
        _ -> accounts.tryPromoteToHouseholdAdmin(leaver.account().getId()));
    var registration = registrationAuthorizedBy(leaver);
    var identity = authTestSupport.freshIdentityOf(leaver);
    try {
      var ended =
          race(
              rowOf("device_registration", registration.getId()),
              () ->
                  accepted(
                      deviceAdministration.revokeDeviceRegistration(
                          identity, registration.getId())),
              deletionOf(leaver, deletion));

      ended.first().get();
      ended.second().get();
      assertDeleted(leaver, deletion);
    } finally {
      registrations.deleteById(registration.getId());
    }
  }

  private <A, B> WriterRace.Ended<A, B> race(
      RowLockTarget heldRow, Callable<A> first, Callable<B> second) throws Exception {
    return raceBuilder(heldRow, first, second).build().run();
  }

  private <A, B> WriterRace.WriterRaceBuilder<A, B> raceBuilder(
      RowLockTarget heldRow, Callable<A> first, Callable<B> second) {
    return WriterRace.<A, B>builder().jdbc(jdbc).heldRow(heldRow).first(first).second(second);
  }

  // Three sessions that the removal of either Account locks, in the order of PostgreSQL. A race
  // that holds the middle one stops both removals at a session: the first one has locked the
  // lowest by then, and the second one waits for it.
  private List<UUID> sessionsSelectingEachOthersProfile(TestIdentity one, TestIdentity other) {
    return Stream.of(
            sessionSelectingProfileOf(one, other),
            sessionSelectingProfileOf(one, other),
            sessionSelectingProfileOf(other, one))
        .sorted(Comparator.comparing(UUID::toString))
        .toList();
  }

  private UUID sessionSelectingProfileOf(TestIdentity identity, TestIdentity selected) {
    return authTestSupport
        .signInAgain(identity.toBuilder().profile(selected.profile()).build())
        .session()
        .getId();
  }

  private List<TestIdentity> ownerFirst(UUID sessionId, TestIdentity one, TestIdentity other) {
    var ownerId = sessions.findById(sessionId).orElseThrow().getAccountId();
    return one.account().getId().equals(ownerId) ? List.of(one, other) : List.of(other, one);
  }

  private UUID select(TestIdentity identity, UUID profileId) {
    sessionContext.saveProfileSelection(authTestSupport.identityOf(identity), profileId);
    return profileId;
  }

  private Callable<UUID> deletionOf(TestIdentity identity, Deletion deletion) {
    if (deletion == Deletion.KEEPING_PROFILE_WITH_PRESENT_MANAGER) {
      managers.saveAndFlush(managerOf(identity.profile().getId(), resident));
    }

    return () -> accepted(tryDelete(identity, deletion));
  }

  private Outcome<UUID, TransferRejections.AdministrativelyDeleteAccount> tryDelete(
      TestIdentity identity, Deletion deletion) {
    return delete(
        commandBuilder(identity)
            .profileCleanup(deletion.cleanup)
            .replacementManagerAccountId(resident.account().getId())
            .build());
  }

  private Outcome<UUID, TransferRejections.AdministrativelyDeleteAccount> tryDelete(
      TestIdentity identity, TestIdentity replacementManager) {
    return delete(
        commandBuilder(identity)
            .profileCleanup(ProfileCleanup.PRESERVE_PROFILE)
            .replacementManagerAccountId(replacementManager.account().getId())
            .build());
  }

  private static AdministrativelyDeleteAccountCommand.AdministrativelyDeleteAccountCommandBuilder
      commandBuilder(TestIdentity identity) {
    return AdministrativelyDeleteAccountCommand.builder()
        .accountId(identity.account().getId())
        .reason("departed");
  }

  private Outcome<UUID, TransferRejections.AdministrativelyDeleteAccount> delete(
      AdministrativelyDeleteAccountCommand command) {
    return accountLifecycle.administrativelyDeleteAccount(
        authTestSupport.freshIdentityOf(administrator), command);
  }

  private Callable<UserAccount> transferOf(TestIdentity identity, SourceHouseholdAccess access) {
    return () ->
        accepted(
            transfer(
                transferBuilder(identity)
                    .destinationHouseholdId(administrator.household().getId())
                    .sourceHouseholdAccess(access)
                    .build()));
  }

  private Callable<UserAccount> transferTo(TestIdentity destination, TestIdentity identity) {
    return () -> accepted(tryTransfer(identity, destination));
  }

  private Outcome<UserAccount, TransferRejections.TransferAccount> tryTransfer(
      TestIdentity identity, TestIdentity destination) {
    return transfer(
        transferBuilder(identity)
            .destinationHouseholdId(destination.household().getId())
            .sourceHouseholdAccess(SourceHouseholdAccess.END)
            .build());
  }

  private static TransferAccountCommand.TransferAccountCommandBuilder transferBuilder(
      TestIdentity identity) {
    return TransferAccountCommand.builder()
        .accountId(identity.account().getId())
        .reason("relocated");
  }

  private Outcome<UserAccount, TransferRejections.TransferAccount> transfer(
      TransferAccountCommand command) {
    return accountLifecycle.transferAccount(
        authTestSupport.freshIdentityOf(administrator), command);
  }

  private Callable<Outcome<UUID, HouseholdDeletionRejections.Delete>> closingOf(
      TestIdentity last, HouseholdClosing closing) {
    var identity = authTestSupport.freshIdentityOf(administrator);
    var householdId = last.household().getId();
    var destinationId = administrator.household().getId();
    return switch (closing) {
      case TRANSFERRING_ACCOUNT ->
          () ->
              householdDeletion.transferLastAccountAndDeleteHousehold(
                  identity,
                  TransferLastAccountAndDeleteHouseholdCommand.builder()
                      .householdId(householdId)
                      .destinationHouseholdId(destinationId)
                      .reason("closing")
                      .build());
      case ERASING_PROFILE ->
          () ->
              householdDeletion.deleteLastAccountAndHousehold(
                  identity,
                  DeleteLastAccountAndHouseholdCommand.builder()
                      .householdId(householdId)
                      .reason("closing")
                      .build());
      case KEEPING_PROFILE ->
          () ->
              householdDeletion.deleteLastAccountAndHouseholdPreservingPersonalProfile(
                  identity,
                  DeleteLastAccountAndHouseholdPreservingPersonalProfileCommand.builder()
                      .householdId(householdId)
                      .destinationHouseholdId(destinationId)
                      .replacementManagerAccountId(administrator.account().getId())
                      .reason("closing")
                      .build());
    };
  }

  private Callable<Outcome<UUID, HouseholdDeletionRejections.Delete>> deletionOfEmpty(
      Household household) {
    var identity = authTestSupport.freshIdentityOf(administrator);
    var command =
        DeleteEmptyHouseholdCommand.builder()
            .householdId(household.getId())
            .reason("closing")
            .build();
    return () -> householdDeletion.deleteEmptyHousehold(identity, command);
  }

  private UUID overrideAudioLanguage(TestIdentity identity, Movie movie) {
    var change =
        LanguageOverrideChange.builder()
            .audioLanguage(OverrideFieldChange.replaceWith(Optional.of(Language.JA)))
            .build();
    return accepted(
            languagePreferences.setLanguageOverride(
                authTestSupport.profileIdentityOf(identity),
                SetLanguageOverrideCommand.builder().itemId(movie.getId()).change(change).build()))
        .getId();
  }

  private Movie savedMovie() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return movies.saveAndFlush(
        Movie.builder().title("Movie").titleSort("Movie").library(library).build());
  }

  // Another Profile of the same Household, which the resident manages too.
  private ProfileManager managementOfAnotherProfileBy(TestIdentity identity) {
    return transactions.execute(_ -> {
      var householdId = identity.household().getId();
      var profile =
          profiles.saveAndFlush(
              ProfileFixture.defaultProfileBuilder().householdId(householdId).build());
      shares.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(householdId)
              .status(ProfileShareStatus.ACTIVE)
              .build());
      managers.saveAndFlush(managerOf(profile.getId(), resident));
      return managers.saveAndFlush(managerOf(profile.getId(), identity));
    });
  }

  private static ProfileManager managerOf(UUID profileId, TestIdentity manager) {
    return ProfileManager.builder()
        .accountId(manager.account().getId())
        .profileId(profileId)
        .build();
  }

  private AccountInvitation invitationIssuedBy(TestIdentity identity) {
    return invitationTo(resident.household(), identity);
  }

  private AccountInvitation invitationTo(Household household, TestIdentity issuer) {
    return invitations.saveAndFlush(
        AccountInvitationFixture.pendingInvitationBuilder()
            .householdId(household.getId())
            .householdName(household.getName())
            .issuerAccountId(issuer.account().getId())
            .build());
  }

  private DeviceRegistration registrationAuthorizedBy(TestIdentity identity) {
    return registrationIn(identity.household(), identity);
  }

  private DeviceRegistration registrationIn(Household household, TestIdentity authorizer) {
    return registrations.saveAndFlush(
        DeviceRegistration.builder()
            .esn(UUID.randomUUID().toString())
            .displayName("Living room TV")
            .householdId(household.getId())
            .authorizingAccountId(authorizer.account().getId())
            .build());
  }

  private ProfileHouseholdShare visit(UUID profileId, UUID householdId) {
    return shares.saveAndFlush(
        ProfileHouseholdShare.builder()
            .profileId(profileId)
            .householdId(householdId)
            .status(ProfileShareStatus.ACTIVE)
            .build());
  }

  private DeviceRegistration deviceOfVisitor(
      TestIdentity visitor, Household visited, UUID selectedProfileId) {
    visit(visitor.profile().getId(), visited.getId());
    var registration = registrationIn(visited, visitor);
    sessions.saveAndFlush(
        AuthSession.builder()
            .accountId(visitor.account().getId())
            .deviceName(registration.getDisplayName())
            .contextHouseholdId(visited.getId())
            .selectedProfileId(selectedProfileId)
            .registrationId(registration.getId())
            .build());
    return registration;
  }

  private ProfileHouseholdShare homeShareOf(TestIdentity identity) {
    return shares
        .findByProfileIdAndHouseholdIdAndStatus(
            identity.profile().getId(), identity.household().getId(), ProfileShareStatus.ACTIVE)
        .orElseThrow();
  }

  private UserAccount storedAccountOf(TestIdentity identity) {
    return accounts.findById(identity.account().getId()).orElseThrow();
  }

  private AuthSession storedSessionOf(TestIdentity identity) {
    return sessions.findById(identity.session().getId()).orElseThrow();
  }

  private void assertDeleted(TestIdentity identity, Deletion deletion) {
    assertThat(accounts.findById(identity.account().getId())).isEmpty();
    assertThat(profiles.findById(identity.profile().getId()).map(Profile::getId))
        .isEqualTo(
            deletion == Deletion.ERASING_PROFILE
                ? Optional.empty()
                : Optional.of(identity.profile().getId()));
  }

  private static void assertFailedWith(Future<?> writer, Class<? extends Throwable> cause) {
    assertThatThrownBy(writer::get)
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(cause);
  }

  private RowLockTarget guardOf(TestIdentity identity) {
    return rowOf("household_guard", identity.household().getId()).toBuilder()
        .keyColumn("household_id")
        .build();
  }

  private RowLockTarget rowOf(String table, UUID rowId) {
    return RowLockTarget.builder().dataSource(dataSource).table(table).rowId(rowId).build();
  }

  private enum Deletion {
    ERASING_PROFILE(ProfileCleanup.ERASE_PROFILE),
    KEEPING_PROFILE_WITH_NEW_MANAGER(ProfileCleanup.PRESERVE_PROFILE),
    KEEPING_PROFILE_WITH_PRESENT_MANAGER(ProfileCleanup.PRESERVE_PROFILE);

    private final ProfileCleanup cleanup;

    Deletion(ProfileCleanup cleanup) {
      this.cleanup = cleanup;
    }
  }

  private enum HouseholdClosing {
    TRANSFERRING_ACCOUNT,
    ERASING_PROFILE,
    KEEPING_PROFILE
  }
}
