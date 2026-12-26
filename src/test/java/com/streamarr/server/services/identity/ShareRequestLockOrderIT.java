package com.streamarr.server.services.identity;

import static com.streamarr.server.jooq.generated.tables.SecurityAuditEvent.SECURITY_AUDIT_EVENT;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ShareSteps;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.WriterRace;
import java.util.List;
import java.util.concurrent.Callable;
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
 * Whoever changes a waiting share request, its Profile or the Profile's managers holds the Profile
 * first, so the second of two such writers waits before it holds anything that the first one needs.
 */
@Tag("IntegrationTest")
@DisplayName("Share Request Lock Order Integration Tests")
class ShareRequestLockOrderIT extends AbstractIntegrationTest {

  @Autowired private ProfileSharingService sharing;
  @Autowired private ProfileAdministrationService profileAdministration;
  @Autowired private ProfileManagerAdministrationService managerAdministration;
  @Autowired private ProfileLifecycleService profileLifecycle;
  @Autowired private ProfileRepository profiles;
  @Autowired private ProfileManagerRepository managers;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private UserAccountRepository accounts;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DSLContext dsl;

  private TestIdentity sam;
  private TestIdentity theo;
  private TestIdentity riverside;
  private TestIdentity serverAdmin;
  private ShareSteps steps;

  @BeforeEach
  void createHouseholds() {
    steps =
        ShareSteps.builder()
            .sharing(sharing)
            .auth(authTestSupport)
            .profiles(profiles)
            .managers(managers)
            .shares(shares)
            .accounts(accounts)
            .transactions(transactions)
            .build();
    sam = authTestSupport.createIdentity();
    theo = authTestSupport.createHouseholdMemberIdentity(sam);
    riverside = authTestSupport.createIdentity();
    serverAdmin = authTestSupport.createAdminIdentity();
  }

  @AfterEach
  void deleteHouseholds() {
    var identities = List.of(serverAdmin, riverside, theo, sam);
    new StoredNotificationRows(dsl)
        .deleteOf(
            identities.stream()
                .map(identity -> RecipientReference.account(identity.account().getId()))
                .toList());
    dsl.deleteFrom(SECURITY_AUDIT_EVENT)
        .where(
            SECURITY_AUDIT_EVENT.ACTOR_ACCOUNT_ID.in(
                sam.account().getId(), serverAdmin.account().getId()))
        .execute();
    identities.forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should keep the share active when the last restriction of its Profile is lifted during the"
          + " acceptance")
  void shouldKeepTheShareActiveWhenTheLastRestrictionOfItsProfileIsLiftedDuringTheAcceptance()
      throws Exception {
    var personal = theosProfileSupervisedBySam();
    var shareRequest = steps.requestShare(sam, personal, riverside);

    var ended = race(shareRequest, () -> accept(shareRequest), () -> liftTheCeilingOf(personal));

    assertThat(ended.first().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(statusOf(shareRequest)).isEqualTo(ProfileShareStatus.ACTIVE);
  }

  @Test
  @DisplayName(
      "Should answer share not found to an acceptance when the last restriction of the Profile was"
          + " lifted first")
  void shouldAnswerShareNotFoundToAnAcceptanceWhenTheLastRestrictionOfTheProfileWasLiftedFirst()
      throws Exception {
    var personal = theosProfileSupervisedBySam();
    var shareRequest = steps.requestShare(sam, personal, riverside);

    var ended = race(shareRequest, () -> liftTheCeilingOf(personal), () -> accept(shareRequest));

    assertThat(ended.first().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second().get())
        .isEqualTo(Outcome.rejected(new ShareRejections.ShareNotFound()));
    assertThat(statusOf(shareRequest)).isEqualTo(ProfileShareStatus.INVALIDATED);
  }

  @Test
  @DisplayName(
      "Should decline a share request when its requester stops managing the restricted Profile"
          + " meanwhile")
  void shouldDeclineAShareRequestWhenItsRequesterStopsManagingTheRestrictedProfileMeanwhile()
      throws Exception {
    var kai = restricted(steps.profileManagedBy("Kai", sam, sam, theo));
    var shareRequest = steps.requestShare(theo, kai, riverside);

    var ended = race(shareRequest, () -> decline(shareRequest), () -> relinquish(kai));

    assertThat(ended.first().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(statusOf(shareRequest)).isEqualTo(ProfileShareStatus.DECLINED);
    assertThat(managers.existsByAccountIdAndProfileId(theo.account().getId(), kai.getId()))
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should answer share not found to a decline when the requester stopped managing the"
          + " restricted Profile first")
  void shouldAnswerShareNotFoundToADeclineWhenTheRequesterStoppedManagingTheRestrictedProfileFirst()
      throws Exception {
    var kai = restricted(steps.profileManagedBy("Kai", sam, sam, theo));
    var shareRequest = steps.requestShare(theo, kai, riverside);

    var ended = race(shareRequest, () -> relinquish(kai), () -> decline(shareRequest));

    assertThat(ended.first().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second().get())
        .isEqualTo(Outcome.rejected(new ShareRejections.ShareNotFound()));
    assertThat(statusOf(shareRequest)).isEqualTo(ProfileShareStatus.INVALIDATED);
  }

  @Test
  @DisplayName(
      "Should answer share not found to a cancellation when the restricted Profile is deleted first")
  void shouldAnswerShareNotFoundToACancellationWhenTheRestrictedProfileIsDeletedFirst()
      throws Exception {
    var kai = restricted(steps.profileManagedBy("Kai", sam, sam, theo));
    var shareRequest = steps.requestShare(theo, kai, riverside);

    var ended = race(shareRequest, () -> delete(kai), () -> cancel(shareRequest));

    assertThat(ended.first().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second().get())
        .isEqualTo(Outcome.rejected(new ShareRejections.ShareNotFound()));
    assertThat(profiles.existsById(kai.getId())).isFalse();
  }

  @Test
  @DisplayName("Should cancel a share request when its restricted Profile is deleted meanwhile")
  void shouldCancelAShareRequestWhenItsRestrictedProfileIsDeletedMeanwhile() throws Exception {
    var kai = restricted(steps.profileManagedBy("Kai", sam, sam, theo));
    var shareRequest = steps.requestShare(theo, kai, riverside);

    var ended = race(shareRequest, () -> cancel(shareRequest), () -> delete(kai));

    assertThat(ended.first().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(ended.second().get()).isInstanceOf(Outcome.Accepted.class);
    assertThat(profiles.existsById(kai.getId())).isFalse();
  }

  /** Both writers meet while the test holds the share request's row, which each of them changes. */
  private WriterRace.Ended<Outcome<?, ?>, Outcome<?, ?>> race(
      ProfileHouseholdShare shareRequest,
      Callable<Outcome<?, ?>> first,
      Callable<Outcome<?, ?>> second)
      throws Exception {
    return WriterRace.<Outcome<?, ?>, Outcome<?, ?>>builder()
        .jdbc(jdbc)
        .heldRow(
            RowLockTarget.builder()
                .dataSource(dataSource)
                .table("profile_household_share")
                .rowId(shareRequest.getId())
                .build())
        .first(first)
        .second(second)
        .build()
        .run();
  }

  private Outcome<?, ?> accept(ProfileHouseholdShare shareRequest) {
    return sharing.acceptProfileShare(authTestSupport.identityOf(riverside), shareRequest.getId());
  }

  private Outcome<?, ?> liftTheCeilingOf(Profile profile) {
    return profileAdministration.removeProfileContentCeiling(
        authTestSupport.freshIdentityOf(sam), profile.getId());
  }

  private Outcome<?, ?> decline(ProfileHouseholdShare shareRequest) {
    return sharing.declineProfileShare(authTestSupport.identityOf(riverside), shareRequest.getId());
  }

  private Outcome<?, ?> relinquish(Profile profile) {
    return managerAdministration.relinquishProfileManagement(
        authTestSupport.identityOf(theo), profile.getId());
  }

  private Outcome<?, ?> cancel(ProfileHouseholdShare shareRequest) {
    return sharing.cancelProfileShare(authTestSupport.identityOf(theo), shareRequest.getId());
  }

  private Outcome<?, ?> delete(Profile profile) {
    return profileLifecycle.administrativelyDeleteProfile(
        authTestSupport.freshIdentityOf(serverAdmin), profile.getId(), "cleans up");
  }

  private ProfileShareStatus statusOf(ProfileHouseholdShare shareRequest) {
    return shares.findById(shareRequest.getId()).orElseThrow().getStatus();
  }

  private Profile theosProfileSupervisedBySam() {
    steps.addManager(theo.profile(), sam);
    return restricted(theo.profile());
  }

  private Profile restricted(Profile profile) {
    return transactions.execute(_ -> {
      var stored = profiles.findById(profile.getId()).orElseThrow();
      stored.setMaximumAllowedRatingAge(12);
      return profiles.saveAndFlush(stored);
    });
  }
}
