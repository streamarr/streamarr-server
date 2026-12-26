package com.streamarr.server.services.identity;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.fixtures.AccountInvitationFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.ChangePasswordCommand;
import com.streamarr.server.services.auth.PasswordChangeResult;
import com.streamarr.server.services.auth.PasswordChangeService;
import com.streamarr.server.services.identity.AccountLifecycleService.AdministrativelyDeleteAccountCommand;
import com.streamarr.server.services.identity.AccountLifecycleService.ProfileCleanup;
import com.streamarr.server.services.identity.AccountLifecycleService.TransferAccountCommand;
import com.streamarr.server.services.identity.CredentialIssuanceService.IssueInvitationForProfileCommand;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.WriterRace;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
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
import org.springframework.transaction.support.TransactionTemplate;

/** A password change against each writer that wants the same Profile, Account or session. */
@Tag("IntegrationTest")
@DisplayName("Password Change Lock Order Integration Tests")
class PasswordChangeLockOrderIT extends AbstractIntegrationTest {

  @Autowired private PasswordChangeService passwordChange;
  @Autowired private SessionContextService sessionContext;
  @Autowired private HouseholdContextService householdContext;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private CredentialIssuanceService credentialIssuance;
  @Autowired private ProfileSharingService profileSharing;
  @Autowired private AuthSessionRepository sessions;
  @Autowired private UserAccountRepository accounts;
  @Autowired private ProfileRepository profiles;
  @Autowired private ProfileManagerRepository managers;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private AccountInvitationRepository invitations;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;

  private final CredentialAttemptSource source = new CredentialAttemptSource();
  private TestIdentity administrator;
  private TestIdentity housemate;
  private TestIdentity caller;

  @BeforeEach
  void createHouseholds() {
    administrator = authTestSupport.createAdminIdentity();
    housemate = authTestSupport.createIdentity();
    caller = authTestSupport.createHouseholdMemberIdentity(housemate);
  }

  @AfterEach
  void deleteHouseholds() {
    source.deleteAttempts(jdbc);
    authTestSupport.deleteIdentity(housemate);
    authTestSupport.deleteIdentity(administrator);
  }

  @Test
  @DisplayName("Should change the password when the caller's session switches Household first")
  void shouldChangePasswordWhenCallersSessionSwitchesHouseholdFirst() throws Exception {
    var visitedId = administrator.household().getId();
    shares.saveAndFlush(
        ProfileHouseholdShare.builder()
            .profileId(caller.profile().getId())
            .householdId(visitedId)
            .status(ProfileShareStatus.ACTIVE)
            .build());
    var identity = authTestSupport.identityOf(caller);

    var ended =
        race(
            rowOf("household", visitedId),
            () -> householdContext.selectHousehold(identity, visitedId),
            changePasswordOf(caller));

    ended.first().get();
    assertThat(ended.second().get().session().getContextHouseholdId()).isEqualTo(visitedId);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SelectedProfile.class)
  @DisplayName("Should change the password when another session is selecting the caller's Profile")
  void shouldChangePasswordWhenAnotherSessionIsSelectingCallersProfile(SelectedProfile selected)
      throws Exception {
    var profileId = profileIdOf(selected);
    select(caller, profileId);
    var otherSession = authTestSupport.signInAgain(caller);

    var ended =
        race(
            guardOf(housemate.household().getId()),
            () -> select(otherSession, profileId),
            changePasswordOf(caller));

    ended.first().get();
    assertThat(ended.second().get().session().getSelectedProfileId()).isEqualTo(profileId);
    assertThat(sessions.findById(otherSession.session().getId()).orElseThrow().getRevokedAt())
        .isNotNull();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SelectedProfile.class)
  @DisplayName("Should refuse a selection in the caller's session when the password changed first")
  void shouldRefuseSelectionInCallersSessionWhenPasswordChangedFirst(SelectedProfile selected)
      throws Exception {
    var profileId = profileIdOf(selected);
    select(caller, profileId);

    var ended =
        race(refreshTokenOf(caller), changePasswordOf(caller), () -> select(caller, profileId));

    assertThat(ended.first().get().session().getSelectedProfileId()).isEqualTo(profileId);
    assertThatThrownBy(ended.second()::get)
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(AuthenticationRequiredException.class);
  }

  @Test
  @DisplayName(
      "Should start the new session without a Profile when the selection changes during the"
          + " password change")
  void shouldStartNewSessionWithoutProfileWhenSelectionChangesDuringPasswordChange()
      throws Exception {
    var ended =
        race(
            guardOf(housemate.household().getId()),
            () -> select(caller, housemate.profile().getId()),
            changePasswordOf(caller));

    ended.first().get();
    assertThat(ended.second().get().session().getSelectedProfileId()).isNull();
  }

  @Test
  @DisplayName(
      "Should start the new session without a Profile when the selected Profile's Account transfers"
          + " first")
  void shouldStartNewSessionWithoutProfileWhenSelectedProfilesAccountTransfersFirst()
      throws Exception {
    select(housemate, caller.profile().getId());
    var share =
        shares
            .findByProfileIdAndHouseholdIdAndStatus(
                caller.profile().getId(), caller.household().getId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();

    var ended =
        race(
            rowOf("profile_household_share", share.getId()),
            transferOfCaller(),
            changePasswordOf(housemate));

    ended.first().get();
    assertThat(ended.second().get().session().getSelectedProfileId()).isNull();
  }

  @Test
  @DisplayName(
      "Should clear the new session's Profile when that Profile's Account transfers after the"
          + " password change")
  void shouldClearNewSessionsProfileWhenThatProfilesAccountTransfersAfterPasswordChange()
      throws Exception {
    select(housemate, caller.profile().getId());

    var ended = race(refreshTokenOf(housemate), changePasswordOf(housemate), transferOfCaller());

    var newSession = ended.first().get().session();
    ended.second().get();
    assertThat(sessions.findById(newSession.getId()).orElseThrow().getSelectedProfileId()).isNull();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ProfileCleanup.class)
  @DisplayName(
      "Should require authentication when the Account is deleted before the password change")
  void shouldRequireAuthenticationWhenAccountIsDeletedBeforePasswordChange(ProfileCleanup cleanup)
      throws Exception {
    var invitation =
        invitations.saveAndFlush(
            AccountInvitationFixture.pendingInvitationBuilder()
                .householdId(caller.household().getId())
                .householdName(caller.household().getName())
                .issuerAccountId(caller.account().getId())
                .build());
    try {
      var ended =
          race(
              rowOf("account_invitation", invitation.getId()),
              deletionOfCaller(cleanup),
              changePasswordOf(caller));

      ended.first().get();
      assertThat(accounts.findById(caller.account().getId())).isEmpty();
      assertThatThrownBy(ended.second()::get)
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(AuthenticationRequiredException.class);
    } finally {
      invitations.deleteById(invitation.getId());
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ProfileCleanup.class)
  @DisplayName("Should delete the Account when its password changes first")
  void shouldDeleteAccountWhenItsPasswordChangesFirst(ProfileCleanup cleanup) throws Exception {
    var ended = race(refreshTokenOf(caller), changePasswordOf(caller), deletionOfCaller(cleanup));

    ended.first().get();
    ended.second().get();
    assertThat(accounts.findById(caller.account().getId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should issue a LINK invitation when its issuer changes the password with that Profile"
          + " selected")
  void shouldIssueLinkInvitationWhenIssuerChangesPasswordWithThatProfileSelected()
      throws Exception {
    var unlinked = unlinkedProfileManagedBy(administrator);
    select(administrator, unlinked.getId());

    var ended =
        race(
            rowOf("profile", unlinked.getId()),
            changePasswordOf(administrator),
            () -> issueLinkInvitationFor(unlinked));

    try {
      assertThat(ended.first().get().session().getSelectedProfileId()).isEqualTo(unlinked.getId());
    } finally {
      invitations.deleteById(ended.second().get());
    }
  }

  @Test
  @DisplayName(
      "Should change the password when the Account is issuing a LINK invitation for its selected"
          + " Profile")
  void shouldChangePasswordWhenAccountIsIssuingLinkInvitationForItsSelectedProfile()
      throws Exception {
    var unlinked = unlinkedProfileManagedBy(administrator);
    select(administrator, unlinked.getId());

    var ended =
        race(
            rowOf("profile", unlinked.getId()),
            () -> issueLinkInvitationFor(unlinked),
            changePasswordOf(administrator));

    invitations.deleteById(ended.first().get());
    assertThat(ended.second().get().session().getSelectedProfileId()).isEqualTo(unlinked.getId());
  }

  @Test
  @DisplayName(
      "Should cancel a share request for the caller's own Profile when the caller changes the"
          + " password")
  void shouldCancelShareRequestOfCallersOwnProfileWhenCallerChangesPassword() throws Exception {
    var shareRequest =
        shares.saveAndFlush(
            ProfileHouseholdShare.builder()
                .profileId(caller.profile().getId())
                .householdId(administrator.household().getId())
                .status(ProfileShareStatus.PENDING)
                .requestedByAccountId(caller.account().getId())
                .expiresAt(Instant.now().plus(Duration.ofDays(1)))
                .build());
    var identity = authTestSupport.identityOf(caller);

    var ended =
        race(
            rowOf("profile", caller.profile().getId()),
            changePasswordOf(caller),
            () -> accepted(profileSharing.cancelProfileShare(identity, shareRequest.getId())));

    assertThat(ended.first().get().session().getSelectedProfileId())
        .isEqualTo(caller.profile().getId());
    assertThat(ended.second().get().getStatus()).isEqualTo(ProfileShareStatus.CANCELED);
  }

  private <A, B> WriterRace.Ended<A, B> race(
      RowLockTarget heldRow, Callable<A> first, Callable<B> second) throws Exception {
    return WriterRace.<A, B>builder()
        .jdbc(jdbc)
        .heldRow(heldRow)
        .first(first)
        .second(second)
        .build()
        .run();
  }

  private UUID select(TestIdentity identity, UUID profileId) {
    sessionContext.saveProfileSelection(authTestSupport.identityOf(identity), profileId);
    return profileId;
  }

  private Callable<PasswordChangeResult> changePasswordOf(TestIdentity identity) {
    var authenticated = authTestSupport.identityOf(identity);
    var command =
        ChangePasswordCommand.builder()
            .currentPassword(authTestSupport.password())
            .newPassword("a brand new passphrase")
            .ipAddress(source.address())
            .build();
    return () -> passwordChange.changePassword(authenticated, command);
  }

  private Callable<Object> transferOfCaller() {
    var actor = authTestSupport.freshIdentityOf(administrator);
    return () ->
        accepted(
            accountLifecycle.transferAccount(
                actor,
                TransferAccountCommand.builder()
                    .accountId(caller.account().getId())
                    .destinationHouseholdId(administrator.household().getId())
                    .sourceHouseholdAccess(SourceHouseholdAccess.END)
                    .reason("relocated")
                    .build()));
  }

  private Callable<Object> deletionOfCaller(ProfileCleanup cleanup) {
    var actor = authTestSupport.freshIdentityOf(administrator);
    return () ->
        accepted(
            accountLifecycle.administrativelyDeleteAccount(
                actor,
                AdministrativelyDeleteAccountCommand.builder()
                    .accountId(caller.account().getId())
                    .profileCleanup(cleanup)
                    .replacementManagerAccountId(housemate.account().getId())
                    .reason("departed")
                    .build()));
  }

  private UUID issueLinkInvitationFor(Profile profile) {
    var issued =
        accepted(
            credentialIssuance.issueAccountInvitationForProfile(
                authTestSupport.identityOf(administrator),
                IssueInvitationForProfileCommand.builder()
                    .recipientEmail("linked-" + UUID.randomUUID() + "@example.com")
                    .householdRole(HouseholdRole.MEMBER)
                    .profileId(profile.getId())
                    .build()));
    return issued.invitation().getId();
  }

  private Profile unlinkedProfileManagedBy(TestIdentity manager) {
    return transactions.execute(_ -> {
      var householdId = manager.household().getId();
      var profile =
          profiles.saveAndFlush(
              ProfileFixture.defaultProfileBuilder().householdId(householdId).build());
      managers.saveAndFlush(
          ProfileManager.builder()
              .accountId(manager.account().getId())
              .profileId(profile.getId())
              .build());
      shares.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(householdId)
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return profile;
    });
  }

  private UUID profileIdOf(SelectedProfile selected) {
    return switch (selected) {
      case OWN -> caller.profile().getId();
      case OF_ANOTHER_ACCOUNT -> housemate.profile().getId();
    };
  }

  private RowLockTarget guardOf(UUID householdId) {
    return rowOf("household_guard", householdId).toBuilder().keyColumn("household_id").build();
  }

  private RowLockTarget refreshTokenOf(TestIdentity identity) {
    return rowOf("refresh_token", identity.session().getId()).toBuilder()
        .keyColumn("session_id")
        .build();
  }

  private RowLockTarget rowOf(String table, UUID rowId) {
    return RowLockTarget.builder().dataSource(dataSource).table(table).rowId(rowId).build();
  }

  private enum SelectedProfile {
    OWN,
    OF_ANOTHER_ACCOUNT
  }
}
