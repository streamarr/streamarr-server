package com.streamarr.server.services.identity;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.events.notification.SharingNotificationKinds;
import com.streamarr.server.services.identity.AccountLifecycleService.TransferAccountCommand;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ShareSteps;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A share request holds the target Household's HouseholdAdmins {@code FOR SHARE} until it commits,
 * and a move changes the Account's row before it dismisses the Account's waiting Notification
 * requests (ADR 0063 §Dismissal), so a moved Account keeps none, whichever commits first.
 */
@Tag("IntegrationTest")
@DisplayName("Share Request Move Race Integration Tests")
class ShareRequestMoveRaceIT extends AbstractIntegrationTest {

  private static final String ANY_STATEMENT = "%";

  @Autowired private ProfileSharingService sharing;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DSLContext dsl;

  private final List<TestIdentity> identities = new ArrayList<>();
  private TestIdentity sam;
  private TestIdentity riverside;
  private TestIdentity riversideAdmin;
  private TestIdentity serverAdmin;
  private ShareSteps steps;
  private StoredNotificationRows rows;

  @BeforeEach
  void setUp() {
    rows = new StoredNotificationRows(dsl);
    steps =
        ShareSteps.builder()
            .sharing(sharing)
            .auth(authTestSupport)
            .profiles(profileRepository)
            .managers(profileManagerRepository)
            .shares(shareRepository)
            .accounts(userAccountRepository)
            .transactions(transactionTemplate)
            .build();
    sam = track(authTestSupport.createIdentity());
    riverside = track(authTestSupport.createIdentity());
    riversideAdmin =
        steps.promoted(track(authTestSupport.createHouseholdMemberIdentity(riverside)));
    serverAdmin = track(authTestSupport.createAdminIdentity());
  }

  @AfterEach
  void tearDown() {
    rows.deleteOf(identities.stream().map(ShareRequestMoveRaceIT::accountOf).toList());
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  /**
   * The test holds the HouseholdAdmin's row {@code FOR SHARE}, so the move waits to change the row
   * while the share request, whose read is also {@code FOR SHARE}, tells the Account and commits;
   * the move's dismissal then finds the new Notification request.
   */
  @Test
  @DisplayName(
      "Should leave the moved Account no waiting Notification request when the share request"
          + " commits first")
  void shouldLeaveTheMovedAccountNoWaitingNotificationRequestWhenTheShareRequestCommitsFirst()
      throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    var rowOfTheMoved =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("user_account")
            .rowId(riversideAdmin.account().getId())
            .shared(true)
            .build();

    ProfileHouseholdShare shareRequest;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var row = lockRow(rowOfTheMoved)) {
      var move = executor.submit(() -> moveToSam(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, row.backendPid(), 1);
      shareRequest =
          executor.submit(() -> steps.requestShare(sam, kai, riverside)).get(10, TimeUnit.SECONDS);
      assertThat(waitingRequests(shareRequest, riversideAdmin)).hasSize(1);

      row.release();
      move.get(10, TimeUnit.SECONDS);
    }

    assertThat(waitingRequests(shareRequest, riversideAdmin)).isEmpty();
    assertThat(waitingRequests(shareRequest, riverside)).hasSize(1);
  }

  /**
   * The move changes the Account's row and dismisses, then parks on its membership, which it locks
   * next; the share request then reads the HouseholdAdmins and waits behind the changed row, so it
   * reads the Household the move commits.
   */
  @Test
  @DisplayName("Should leave the moved Account no waiting request when the move commits first")
  void shouldLeaveTheMovedAccountNoWaitingRequestWhenTheMoveCommitsFirst() throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    var membership =
        shareRepository
            .findByProfileIdAndHouseholdIdAndStatus(
                riversideAdmin.profile().getId(),
                riversideAdmin.household().getId(),
                ProfileShareStatus.ACTIVE)
            .orElseThrow();
    var membershipOfTheMoved =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("profile_household_share")
            .rowId(membership.getId())
            .build();

    ProfileHouseholdShare shareRequest;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var membershipLock = lockRow(membershipOfTheMoved)) {
      var move = executor.submit(() -> moveToSam(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, membershipLock.backendPid(), 1);
      var requesting = executor.submit(() -> steps.requestShare(sam, kai, riverside));
      await()
          .atMost(Duration.ofSeconds(10))
          .until(
              () -> waitersBehind(jdbcTemplate, membershipLock.backendPid(), ANY_STATEMENT) == 2);
      assertThat(requesting.isDone()).isFalse();

      membershipLock.release();
      move.get(10, TimeUnit.SECONDS);
      shareRequest = requesting.get(10, TimeUnit.SECONDS);
    }

    assertThat(waitingRequests(shareRequest, riversideAdmin)).isEmpty();
    assertThat(waitingRequests(shareRequest, riverside)).hasSize(1);
  }

  /** A ServerAdmin moves the Account to Sam's Household; it stays a visitor where it was. */
  private Outcome<?, ?> moveToSam(TestIdentity account) {
    var outcome =
        accountLifecycle.transferAccount(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferAccountCommand.builder()
                .accountId(account.account().getId())
                .destinationHouseholdId(sam.household().getId())
                .sourceHouseholdAccess(SourceHouseholdAccess.KEEP_AS_VISITOR)
                .reason("moved in with Sam")
                .build());
    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    return outcome;
  }

  /** The recipient's Notification requests about the share request that no event has resolved. */
  private List<StoredNotificationRows.Row> waitingRequests(
      ProfileHouseholdShare shareRequest, TestIdentity recipient) {
    return rows.about(SubjectReference.profileShare(shareRequest.getId())).stream()
        .filter(row -> row.recipient().equals(accountOf(recipient)))
        .filter(row -> row.kind().equals(SharingNotificationKinds.PROFILE_SHARE_REQUESTED.name()))
        .filter(row -> row.resolution().isEmpty())
        .toList();
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }

  private static RecipientReference accountOf(TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }
}
