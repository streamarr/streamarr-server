package com.streamarr.server.services.identity;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.identity.AccountLifecycleService.AdministrativelyDeleteAccountCommand;
import com.streamarr.server.services.identity.AccountLifecycleService.ProfileCleanup;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdCommand;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ShareSteps;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.TestFixtureWork;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A share request holds its Profile from its first statement until it commits, and deleting a
 * Profile dismisses every Notification about its shares (ADR 0063 §Dismissal). So a Profile deleted
 * while a share request for it commits leaves no Notification about it, however it is deleted.
 */
@Tag("IntegrationTest")
@DisplayName("Profile Deletion Share Request Race Integration Tests")
class ProfileDeletionShareRequestRaceIT extends AbstractIntegrationTest {

  private static final String SHARE_REQUEST_COMMIT = "commit";

  @Autowired private ProfileSharingService sharing;
  @Autowired private ProfileLifecycleService profileLifecycle;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private HouseholdDeletionService householdDeletion;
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
    serverAdmin = track(authTestSupport.createAdminIdentity());
  }

  @AfterEach
  void tearDown() {
    rows.deleteOf(identities.stream().map(ProfileDeletionShareRequestRaceIT::accountOf).toList());
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  /**
   * The test holds the guard of the share request's target Household, which the share request takes
   * at its commit, so the share request waits there holding its Profile, its share and its
   * Notification requests; the deletion then waits for the Profile behind it.
   */
  @ParameterizedTest
  @EnumSource(ProfileDeletion.class)
  @DisplayName(
      "Should leave no Notification about a share request when its Profile is deleted while the"
          + " share request commits")
  void
      shouldLeaveNoNotificationAboutAShareRequestWhenItsProfileIsDeletedWhileTheShareRequestCommits(
          ProfileDeletion deletion) throws Exception {
    var doomed = deletion.doomedProfile(this);
    var code = authTestSupport.shareCodeFor(riverside);
    var guardOfTheTarget =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("household_guard")
            .keyColumn("household_id")
            .rowId(riverside.household().getId())
            .build();

    ProfileHouseholdShare shareRequest;
    Outcome<?, ?> deleted;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var guard = lockRow(guardOfTheTarget)) {
      var requesting = executor.submit(() -> requestShare(doomed.profile(), code));
      awaitWaitersBehind(jdbcTemplate, guard.backendPid(), 1);
      assertThat(waitersBehind(jdbcTemplate, guard.backendPid(), SHARE_REQUEST_COMMIT))
          .as("the share request waits at its commit")
          .isOne();
      var deleting = executor.submit(() -> deletion.delete(this, doomed));
      awaitWaitersBehind(jdbcTemplate, guard.backendPid(), 2);

      guard.release();
      shareRequest = requesting.get(10, TimeUnit.SECONDS);
      deleted = deleting.get(10, TimeUnit.SECONDS);
    }

    assertThat(deleted).isInstanceOf(Outcome.Accepted.class);
    assertThat(profileRepository.findById(doomed.profile().getId())).isEmpty();
    assertThat(rows.about(SubjectReference.profileShare(shareRequest.getId()))).isEmpty();
    assertThat(rows.of(accountOf(riverside))).isEmpty();
  }

  /** How the Profile is deleted. */
  enum ProfileDeletion {
    BY_A_SERVER_ADMIN,
    WITH_ITS_ACCOUNT,
    WITH_ITS_HOUSEHOLD;

    Doomed doomedProfile(ProfileDeletionShareRequestRaceIT test) {
      return switch (this) {
        case BY_A_SERVER_ADMIN ->
            new Doomed(test.steps.profileManagedBy("Kai", test.sam, test.sam), test.sam);
        case WITH_ITS_ACCOUNT -> {
          var brook = test.track(test.authTestSupport.createHouseholdMemberIdentity(test.sam));
          yield new Doomed(brook.profile(), brook);
        }
        case WITH_ITS_HOUSEHOLD -> {
          var lakeside = test.track(test.authTestSupport.createIdentity());
          yield new Doomed(test.steps.profileManagedBy("Ollie", lakeside, lakeside), lakeside);
        }
      };
    }

    Outcome<?, ?> delete(ProfileDeletionShareRequestRaceIT test, Doomed doomed) {
      var actor = test.authTestSupport.freshIdentityOf(test.serverAdmin);
      return switch (this) {
        case BY_A_SERVER_ADMIN ->
            test.profileLifecycle.administrativelyDeleteProfile(
                actor, doomed.profile().getId(), "a duplicate");
        case WITH_ITS_ACCOUNT ->
            test.accountLifecycle.administrativelyDeleteAccount(
                actor,
                AdministrativelyDeleteAccountCommand.builder()
                    .accountId(doomed.manager().account().getId())
                    .profileCleanup(ProfileCleanup.ERASE_PROFILE)
                    .reason("left")
                    .build());
        case WITH_ITS_HOUSEHOLD ->
            test.householdDeletion.deleteLastAccountAndHousehold(
                actor,
                DeleteLastAccountAndHouseholdCommand.builder()
                    .householdId(doomed.manager().household().getId())
                    .reason("closing")
                    .build());
      };
    }
  }

  /** The Profile to delete, and the identity whose Account or Household goes with it. */
  private record Doomed(Profile profile, TestIdentity manager) {}

  /**
   * A ServerAdmin requests to share the Profile with Riverside, with a code that Riverside issued.
   */
  private ProfileHouseholdShare requestShare(Profile profile, String code) {
    return sharing
        .requestProfileShare(
            authTestSupport.identityOf(serverAdmin),
            profile.getId(),
            ShareCodeCommand.builder().code(code).ipAddress(ShareSteps.IP_ADDRESS).build())
        .fold(
            share -> share,
            rejection -> {
              throw new IllegalStateException("The share request was refused: " + rejection);
            });
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }

  private static RecipientReference accountOf(TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }
}
