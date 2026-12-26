package com.streamarr.server.services.identity;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.repositories.auth.HouseholdRepository;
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
import java.sql.Connection;
import java.sql.SQLException;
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
 * and a demotion changes the role before it dismisses the Account's waiting Notification requests
 * (ADR 0063 §Dismissal), so a demoted Account keeps none, whichever commits first.
 */
@Tag("IntegrationTest")
@DisplayName("Share Request Demotion Race Integration Tests")
class ShareRequestDemotionRaceIT extends AbstractIntegrationTest {

  private static final String ANY_STATEMENT = "%";

  @Autowired private ProfileSharingService sharing;
  @Autowired private AccountAdministrationService accountAdministration;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private HouseholdRepository householdRepository;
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
  private Household lakeside;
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
    lakeside = householdRepository.saveAndFlush(Household.builder().name("Lakeside").build());
  }

  @AfterEach
  void tearDown() {
    rows.deleteOf(identities.stream().map(ShareRequestDemotionRaceIT::accountOf).toList());
    identities.reversed().forEach(authTestSupport::deleteIdentity);
    if (householdRepository.existsById(lakeside.getId())) {
      householdRepository.deleteById(lakeside.getId());
    }
  }

  /**
   * The demotion changes the role and then parks on a share code that the demoted Account issued,
   * which it invalidates before it commits; the share request then reads the HouseholdAdmins and
   * waits behind the changed row, so it reads the role the demotion commits.
   */
  @Test
  @DisplayName(
      "Should leave the demoted Account no waiting request when the demotion commits first")
  void shouldLeaveTheDemotedAccountNoWaitingRequestWhenTheDemotionCommitsFirst() throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    authTestSupport.shareCodeFor(riversideAdmin);
    var codesOfTheDemoted =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("share_code")
            .keyColumn("issuer_account_id")
            .rowId(riversideAdmin.account().getId())
            .build();

    ProfileHouseholdShare shareRequest;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var codes = lockRow(codesOfTheDemoted)) {
      var demotion = executor.submit(() -> demote(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, codes.backendPid(), 1);
      var requesting = executor.submit(() -> steps.requestShare(sam, kai, riverside));
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> waitersBehind(jdbcTemplate, codes.backendPid(), ANY_STATEMENT) == 2);
      assertThat(requesting.isDone()).isFalse();

      codes.release();
      demotion.get(10, TimeUnit.SECONDS);
      shareRequest = requesting.get(10, TimeUnit.SECONDS);
    }

    assertThat(waitingRequests(shareRequest, riversideAdmin)).isEmpty();
    assertThat(waitingRequests(shareRequest, riverside)).hasSize(1);
  }

  /**
   * The test holds the HouseholdAdmin's row {@code FOR SHARE}, so the demotion waits to change the
   * role while the share request, whose read is also {@code FOR SHARE}, tells the Account and
   * commits; the demotion's dismissal then finds the new Notification request.
   */
  @Test
  @DisplayName(
      "Should leave the demoted Account no waiting Notification request when the share request"
          + " commits first")
  void shouldLeaveTheDemotedAccountNoWaitingNotificationRequestWhenTheShareRequestCommitsFirst()
      throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    var rowOfTheDemoted =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("user_account")
            .rowId(riversideAdmin.account().getId())
            .shared(true)
            .build();

    ProfileHouseholdShare shareRequest;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var row = lockRow(rowOfTheDemoted)) {
      var demotion = executor.submit(() -> demote(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, row.backendPid(), 1);
      shareRequest =
          executor.submit(() -> steps.requestShare(sam, kai, riverside)).get(10, TimeUnit.SECONDS);
      assertThat(waitingRequests(shareRequest, riversideAdmin)).hasSize(1);

      row.release();
      demotion.get(10, TimeUnit.SECONDS);
    }

    assertThat(waitingRequests(shareRequest, riversideAdmin)).isEmpty();
    assertThat(waitingRequests(shareRequest, riverside)).hasSize(1);
  }

  /**
   * The share request spends a code that the demoted Account issued and waits on the target
   * Household's row; the demotion then changes the role and invalidates the Account's codes. A
   * share request that held the code and then waited for the Account would deadlock with it.
   */
  @Test
  @DisplayName(
      "Should leave the demoted Account no waiting Notification request when the share request spent"
          + " its own code")
  void shouldLeaveTheDemotedAccountNoWaitingNotificationRequestWhenTheShareRequestSpentItsOwnCode()
      throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    var code = authTestSupport.shareCodeFor(riversideAdmin);
    var targetHousehold =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("household")
            .rowId(riverside.household().getId())
            .build();

    ProfileHouseholdShare shareRequest;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var household = lockRow(targetHousehold)) {
      var requesting = executor.submit(() -> requestShare(kai, code));
      awaitWaitersBehind(jdbcTemplate, household.backendPid(), 1);
      var demotion = executor.submit(() -> demote(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, household.backendPid(), 2);

      household.release();
      shareRequest = requesting.get(10, TimeUnit.SECONDS);
      demotion.get(10, TimeUnit.SECONDS);
    }

    assertThat(waitingRequests(shareRequest, riversideAdmin)).isEmpty();
    assertThat(waitingRequests(shareRequest, riverside)).hasSize(1);
  }

  /**
   * The disable holds the issuer's Account and waits on the issuer's session, before it invalidates
   * the issuer's codes. A share request that held the code while it waits for the Account would
   * deadlock with it.
   */
  @Test
  @DisplayName("Should refuse the share request when the issuer of its code is disabled first")
  void shouldRefuseTheShareRequestWhenTheIssuerOfItsCodeIsDisabledFirst() throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    var code = authTestSupport.shareCodeFor(riversideAdmin);
    var sessionOfTheIssuer =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("auth_session")
            .rowId(riversideAdmin.session().getId())
            .build();

    Outcome<?, ?> disabled;
    Outcome<ProfileHouseholdShare, ShareRejections.Request> requested;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var session = lockRow(sessionOfTheIssuer)) {
      var disabling = executor.submit(() -> disable(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, session.backendPid(), 1);
      var requesting = executor.submit(() -> tryRequestShare(kai, code));
      awaitWaitersBehind(jdbcTemplate, session.backendPid(), 2);

      session.release();
      disabled = disabling.get(10, TimeUnit.SECONDS);
      requested = requesting.get(10, TimeUnit.SECONDS);
    }

    assertThat(disabled).isInstanceOf(Outcome.Accepted.class);
    assertThat(requested).isEqualTo(Outcome.rejected(new ShareCodeRejections.ShareCodeRefused()));
  }

  /**
   * The Account's move makes it Lakeside's HouseholdAdmin and waits on its old membership. The
   * test's SHARE lock on the Account table holds the demotion's write behind the move, so the share
   * request tells the Account and commits before the demotion changes the role, now in Lakeside.
   */
  @Test
  @DisplayName(
      "Should leave the demoted Account no waiting Notification request when it moved and was told"
          + " of a share request after the demotion read it")
  void
      shouldLeaveTheDemotedAccountNoWaitingNotificationRequestWhenItMovedAndWasToldOfAShareRequestAfterTheDemotionReadIt()
          throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    var code = authTestSupport.shareCodeFor(serverAdmin, lakeside.getId());
    var membership =
        shareRepository
            .findByProfileIdAndHouseholdIdAndStatus(
                riversideAdmin.profile().getId(),
                riversideAdmin.household().getId(),
                ProfileShareStatus.ACTIVE)
            .orElseThrow();
    var membershipOfTheDemoted =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("profile_household_share")
            .rowId(membership.getId())
            .build();

    ProfileHouseholdShare shareRequest;
    TestIdentity lakesideAdmin;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var accountTable = dataSource.getConnection();
        var membershipLock = lockRow(membershipOfTheDemoted)) {
      accountTable.setAutoCommit(false);
      var move = executor.submit(() -> moveToLakeside(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, membershipLock.backendPid(), 1);
      lakesideAdmin = track(householdAdminOfLakeside());
      var accountWritesHeld = executor.submit(() -> holdAccountWrites(accountTable));
      awaitWaitersBehind(jdbcTemplate, membershipLock.backendPid(), 2);
      var demotion = executor.submit(() -> demote(riversideAdmin));
      awaitWaitersBehind(jdbcTemplate, membershipLock.backendPid(), 3);

      membershipLock.release();
      move.get(10, TimeUnit.SECONDS);
      accountWritesHeld.get(10, TimeUnit.SECONDS);
      awaitWaitersBehind(jdbcTemplate, backendPid(accountTable), 1);
      shareRequest = executor.submit(() -> requestShare(kai, code)).get(10, TimeUnit.SECONDS);
      assertThat(waitingRequests(shareRequest, riversideAdmin)).hasSize(1);
      assertThat(demotion.isDone()).isFalse();

      accountTable.rollback();
      demotion.get(10, TimeUnit.SECONDS);
    }

    var demoted = userAccountRepository.findById(riversideAdmin.account().getId()).orElseThrow();
    assertThat(demoted.getHouseholdId()).isEqualTo(lakeside.getId());
    assertThat(demoted.getHouseholdRole()).isEqualTo(HouseholdRole.MEMBER);
    assertThat(waitingRequests(shareRequest, riversideAdmin)).isEmpty();
    assertThat(waitingRequests(shareRequest, lakesideAdmin)).hasSize(1);
  }

  /** Sam sends a share request for the Profile to the Household the code is for. */
  private ProfileHouseholdShare requestShare(Profile profile, String code) {
    return tryRequestShare(profile, code)
        .fold(
            share -> share,
            rejection -> {
              throw new IllegalStateException("The share request was refused: " + rejection);
            });
  }

  private Outcome<ProfileHouseholdShare, ShareRejections.Request> tryRequestShare(
      Profile profile, String code) {
    return sharing.requestProfileShare(
        authTestSupport.identityOf(sam),
        profile.getId(),
        ShareCodeCommand.builder().code(code).ipAddress(ShareSteps.IP_ADDRESS).build());
  }

  private Outcome<?, ?> disable(TestIdentity account) {
    return accountAdministration.disableAccount(
        authTestSupport.freshIdentityOf(serverAdmin), account.account().getId());
  }

  /** A ServerAdmin moves the Account to Lakeside; it stays a visitor where it was. */
  private Outcome<?, ?> moveToLakeside(TestIdentity account) {
    var outcome =
        accountLifecycle.transferAccount(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferAccountCommand.builder()
                .accountId(account.account().getId())
                .destinationHouseholdId(lakeside.getId())
                .sourceHouseholdAccess(SourceHouseholdAccess.KEEP_AS_VISITOR)
                .reason("moved to Lakeside")
                .build());
    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    return outcome;
  }

  /** A new Account of Lakeside, made its HouseholdAdmin in the transaction that adds it. */
  private TestIdentity householdAdminOfLakeside() {
    var ofLakeside = TestIdentity.builder().household(lakeside).build();
    return transactionTemplate.execute(_ -> {
      var member = authTestSupport.createHouseholdMemberIdentity(ofLakeside);
      userAccountRepository.tryPromoteToHouseholdAdmin(member.account().getId());
      return member;
    });
  }

  /**
   * Takes the Account table in SHARE mode on the connection: it waits behind a transaction that
   * wrote an Account, and an Account write asked for after it waits behind it.
   */
  private static Void holdAccountWrites(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("LOCK TABLE user_account IN SHARE MODE");
    }

    return null;
  }

  private Outcome<?, ?> demote(TestIdentity householdAdmin) {
    var outcome =
        accountAdministration.revokeHouseholdAdmin(
            authTestSupport.freshIdentityOf(serverAdmin), householdAdmin.account().getId());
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
