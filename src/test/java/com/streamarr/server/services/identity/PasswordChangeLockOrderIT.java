package com.streamarr.server.services.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.services.auth.ChangePasswordCommand;
import com.streamarr.server.services.auth.PasswordChangeResult;
import com.streamarr.server.services.auth.PasswordChangeService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.WriterRace;
import java.util.UUID;
import java.util.concurrent.Callable;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** A password change against each writer that wants the same Profile, Account or session. */
@Tag("IntegrationTest")
@DisplayName("Password Change Lock Order Integration Tests")
class PasswordChangeLockOrderIT extends AbstractIntegrationTest {

  @Autowired private PasswordChangeService passwordChange;
  @Autowired private HouseholdContextService householdContext;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private AuthTestSupport authTestSupport;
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

  private RowLockTarget rowOf(String table, UUID rowId) {
    return RowLockTarget.builder().dataSource(dataSource).table(table).rowId(rowId).build();
  }
}
