package com.streamarr.server.services.identity;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.exceptions.ProfileAccessDeniedException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.TestFixtureWork;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The end of a share writes the share first and locks the Household at commit. A selection locks
 * the Household first, so the two must meet at the Profile or they deadlock.
 */
@Tag("IntegrationTest")
@DisplayName("Profile Selection During Share End Integration Tests")
class ProfileSelectionDuringShareEndIT extends AbstractIntegrationTest {

  @Autowired private SessionContextService sessionContext;
  @Autowired private ProfileSharingService profileSharing;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private AuthSessionRepository sessions;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;

  private TestIdentity host;
  private TestIdentity visitor;

  @BeforeEach
  void createHouseholds() {
    host = authTestSupport.createIdentity();
    visitor = authTestSupport.createIdentity();
  }

  @AfterEach
  void deleteHouseholds() {
    authTestSupport.deleteIdentity(visitor);
    authTestSupport.deleteIdentity(host);
  }

  @Test
  @DisplayName("Should refuse the selection when the end of the Profile's share came first")
  void shouldRefuseSelectionWhenEndOfProfilesShareCameFirst() throws Exception {
    var share = shareVisitorWithHost();
    var hostIdentity = authTestSupport.identityOf(host);
    var selected = authTestSupport.signInAgain(host.toBuilder().profile(visitor.profile()).build());

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var selectedSession = lockRow(sessionOf(selected))) {
      var ending =
          executor.submit(() -> profileSharing.endProfileShare(hostIdentity, share.getId()));
      awaitWaitersBehind(jdbc, selectedSession.backendPid(), 1);

      // The end has written the share now and still has to lock the Household.
      var selecting =
          executor.submit(
              () -> sessionContext.saveProfileSelection(hostIdentity, visitor.profile().getId()));
      awaitWaitersBehind(jdbc, selectedSession.backendPid(), 2);
      selectedSession.release();

      assertThat(accepted(ending.get(10, TimeUnit.SECONDS)).getStatus())
          .isEqualTo(ProfileShareStatus.ENDED);
      assertThatThrownBy(() -> selecting.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(ProfileAccessDeniedException.class);
    }

    assertThat(sessions.findById(selected.session().getId()).orElseThrow().getSelectedProfileId())
        .isNull();
  }

  private ProfileHouseholdShare shareVisitorWithHost() {
    return shares.saveAndFlush(
        ProfileHouseholdShare.builder()
            .profileId(visitor.profile().getId())
            .householdId(host.household().getId())
            .status(ProfileShareStatus.ACTIVE)
            .build());
  }

  private RowLockTarget sessionOf(TestIdentity identity) {
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("auth_session")
        .rowId(identity.session().getId())
        .build();
  }
}
