package com.streamarr.server.services.identity;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.PasswordResetCode;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.ChangePasswordCommand;
import com.streamarr.server.services.auth.OpaqueOneTimeCodes;
import com.streamarr.server.services.auth.PasswordChangeService;
import com.streamarr.server.services.auth.PasswordResetService;
import com.streamarr.server.services.auth.RedeemPasswordResetCommand;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Profile selection locks the Profile, then the Household, then the session. A credential write
 * locks the session, so waiting for either of the other two would deadlock.
 */
@Tag("IntegrationTest")
@DisplayName("Profile Selection During Credential Write Integration Tests")
class ProfileSelectionDuringCredentialWriteIT extends AbstractIntegrationTest {

  @Autowired private SessionContextService sessionContext;
  @Autowired private PasswordResetService passwordReset;
  @Autowired private PasswordChangeService passwordChange;
  @Autowired private OpaqueOneTimeCodes opaqueCodes;
  @Autowired private PasswordResetCodeRepository resetCodes;
  @Autowired private AuthSessionRepository sessions;
  @Autowired private UserAccountRepository accounts;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;

  private final CredentialAttemptSource source = new CredentialAttemptSource();
  private TestIdentity caller;
  private TestIdentity housemate;

  @BeforeEach
  void createHousehold() {
    caller = authTestSupport.createIdentity();
    housemate = authTestSupport.createHouseholdMemberIdentity(caller);
  }

  @AfterEach
  void deleteHousehold() {
    source.deleteAttempts(jdbc);
    authTestSupport.deleteIdentity(caller);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SelectedProfile.class)
  @DisplayName("Should redeem a ServerAdmin's code when the Account is selecting a Profile")
  void shouldRedeemServerAdminsCodeWhenAccountIsSelectingProfile(SelectedProfile selected)
      throws Exception {
    var identity = authTestSupport.identityOf(caller);
    var profileId = profileIdOf(selected);
    var redemption = redemptionOf(issueServerAdminsCode());

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var household = lockRow(householdOfCaller())) {
      var selecting =
          executor.submit(() -> sessionContext.saveProfileSelection(identity, profileId));
      awaitWaitersBehind(jdbc, household.backendPid(), 1);

      // The selection holds the Profile now and takes the session as soon as it gets the Household.
      executor.submit(() -> passwordReset.redeem(redemption)).get(10, TimeUnit.SECONDS);
      household.release();

      assertThatThrownBy(() -> selecting.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(AuthenticationRequiredException.class);
    }

    assertThat(accounts.findById(caller.account().getId()).orElseThrow().getPasswordRevision())
        .isNotEqualTo(caller.account().getPasswordRevision());
    assertThat(sessions.findById(caller.session().getId()).orElseThrow().getRevokedAt())
        .isNotNull();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SelectedProfile.class)
  @DisplayName("Should change the password when another session is selecting the caller's Profile")
  void shouldChangePasswordWhenAnotherSessionIsSelectingCallersProfile(SelectedProfile selected)
      throws Exception {
    var profileId = profileIdOf(selected);
    var identity = authTestSupport.identityOf(caller);
    sessionContext.saveProfileSelection(identity, profileId);
    var otherSession = authTestSupport.signInAgain(caller);
    var otherIdentity = authTestSupport.identityOf(otherSession);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var household = lockRow(householdOfCaller())) {
      var selecting =
          executor.submit(() -> sessionContext.saveProfileSelection(otherIdentity, profileId));
      awaitWaitersBehind(jdbc, household.backendPid(), 1);

      // The selection holds the Profile now, and the caller's new session refers to that Profile.
      var changed =
          executor
              .submit(() -> passwordChange.changePassword(identity, passwordChangeCommand()))
              .get(10, TimeUnit.SECONDS);
      household.release();

      assertThatThrownBy(() -> selecting.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(AuthenticationRequiredException.class);
      assertThat(changed.session().getSelectedProfileId()).isEqualTo(profileId);
    }

    assertThat(sessions.findById(otherSession.session().getId()).orElseThrow().getRevokedAt())
        .isNotNull();
  }

  private ChangePasswordCommand passwordChangeCommand() {
    return ChangePasswordCommand.builder()
        .currentPassword(authTestSupport.password())
        .newPassword("a brand new passphrase")
        .ipAddress(source.address())
        .build();
  }

  private String issueServerAdminsCode() {
    var generated = opaqueCodes.issue();
    resetCodes.saveAndFlush(
        PasswordResetCode.builder()
            .accountId(caller.account().getId())
            .issuerAccountId(caller.account().getId())
            .expiresAt(Instant.now().plus(Duration.ofHours(1)))
            .publicId(generated.publicId())
            .secretDigest(generated.digest())
            .build());
    return generated.code();
  }

  private RedeemPasswordResetCommand redemptionOf(String code) {
    return RedeemPasswordResetCommand.builder()
        .code(code)
        .newPassword("a brand new passphrase")
        .ipAddress(source.address())
        .build();
  }

  private RowLockTarget householdOfCaller() {
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("household_guard")
        .keyColumn("household_id")
        .rowId(caller.household().getId())
        .build();
  }

  private UUID profileIdOf(SelectedProfile selected) {
    return switch (selected) {
      case OWN -> caller.profile().getId();
      case OF_ANOTHER_ACCOUNT -> housemate.profile().getId();
    };
  }

  private enum SelectedProfile {
    OWN,
    OF_ANOTHER_ACCOUNT
  }
}
