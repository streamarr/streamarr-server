package com.streamarr.server.repositories.auth;

import static com.streamarr.server.support.TestFixtureAuditActorConfiguration.TEST_FIXTURE_ACTOR_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.ShareStatusFilter;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.TestFixtureWork;
import com.streamarr.server.support.security.WithAccountContext;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Profile Household Share Repository Custom Implementation Integration Tests")
@WithAccountContext
@Transactional
class ProfileHouseholdShareRepositoryCustomImplIT extends AbstractIntegrationTest {

  @Autowired private HouseholdRepository householdRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private DSLContext dsl;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DataSource dataSource;
  @Autowired private AuthTestSupport authTestSupport;

  @Test
  @DisplayName("Should fill the audit columns from the transaction when inserting a home share")
  void shouldFillTheAuditColumnsFromTheTransactionWhenInsertingAHomeShare() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var ids =
        transactions.execute(_ -> {
          var household =
              householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
          var profile =
              profileRepository.saveAndFlush(
                  ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
          shareRepository.ensureActiveMembershipShare(profile.getId(), household.getId(), now);
          return new ProfileHouseholdIds(profile.getId(), household.getId());
        });
    var transactionTime = dsl.select(DSL.currentOffsetDateTime()).fetchSingle().value1();

    var share =
        shareRepository
            .findByProfileIdAndHouseholdIdAndStatus(
                ids.profileId(), ids.householdId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();

    // The test transaction begins before the signed-in context exists, so it names the test
    // fixture actor.
    assertSoftly(softly -> {
      softly.assertThat(share.getCreatedOn()).isEqualTo(transactionTime.toInstant());
      softly.assertThat(share.getLastModifiedOn()).isEqualTo(transactionTime.toInstant());
      softly.assertThat(share.getCreatedBy()).isEqualTo(TEST_FIXTURE_ACTOR_ID);
      softly.assertThat(share.getLastModifiedBy()).isEqualTo(TEST_FIXTURE_ACTOR_ID);
    });
  }

  @Test
  @DisplayName("Should preserve an expired share request when creating a structural home share")
  void shouldPreserveExpiredShareRequestWhenCreatingStructuralHomeShare() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var household =
        householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var profile =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var expiredShareRequest =
        shareRepository.saveAndFlush(
            ProfileHouseholdShare.builder()
                .profileId(profile.getId())
                .householdId(household.getId())
                .status(ProfileShareStatus.PENDING)
                .expiresAt(now.minusSeconds(1))
                .build());

    shareRepository.ensureActiveMembershipShare(profile.getId(), household.getId(), now);

    var preservedShareRequest =
        shareRepository.findByIdAndReloadFromDatabase(expiredShareRequest.getId()).orElseThrow();
    var structuralShare =
        shareRepository
            .findByProfileIdAndHouseholdIdAndStatus(
                profile.getId(), household.getId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();
    assertSoftly(softly -> {
      softly.assertThat(preservedShareRequest.getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
      softly.assertThat(preservedShareRequest.getDecidedAt()).isEqualTo(now);
      softly.assertThat(structuralShare.getId()).isNotEqualTo(expiredShareRequest.getId());
      softly.assertThat(structuralShare.isStructural()).isTrue();
    });
  }

  @Test
  @DisplayName(
      "Should store EXPIRED on only the share requests whose time ran out when pending ones are"
          + " expired")
  void shouldStoreExpiredOnOnlyTheShareRequestsWhoseTimeRanOutWhenPendingOnesAreExpired() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var home = householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var away = householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var profile =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    var lapsed =
        shareRepository.saveAndFlush(
            shareRequest(profile.getId(), home.getId(), now.minusSeconds(1)));
    var live =
        shareRepository.saveAndFlush(
            shareRequest(profile.getId(), away.getId(), now.plusSeconds(60)));
    var elsewhere =
        householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    // Accepting a share request keeps the expiry it was requested with.
    var accepted =
        shareRepository.saveAndFlush(
            ProfileHouseholdShare.builder()
                .profileId(profile.getId())
                .householdId(elsewhere.getId())
                .status(ProfileShareStatus.ACTIVE)
                .expiresAt(now.minusSeconds(1))
                .build());

    var expired = shareRepository.expirePending(now);

    assertThat(expired)
        .contains(
            ChangedShare.builder()
                .shareId(lapsed.getId())
                .profileId(profile.getId())
                .householdId(home.getId())
                .status(ProfileShareStatus.EXPIRED)
                .expiresAt(Optional.of(now.minusSeconds(1)))
                .build())
        .extracting(ChangedShare::shareId)
        .doesNotContain(live.getId(), accepted.getId());
    assertSoftly(softly -> {
      var stored = shareRepository.findByIdAndReloadFromDatabase(lapsed.getId()).orElseThrow();
      softly.assertThat(stored.getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
      softly.assertThat(stored.getDecidedAt()).isEqualTo(now);
      softly.assertThat(statusOf(live)).isEqualTo(ProfileShareStatus.PENDING);
      softly.assertThat(statusOf(accepted)).isEqualTo(ProfileShareStatus.ACTIVE);
    });
  }

  @Test
  @DisplayName(
      "Should find only the share requests to the Household still pending at the instant when"
          + " finding its pending share requests")
  void
      shouldFindOnlyTheShareRequestsToTheHouseholdStillPendingWhenFindingItsPendingShareRequests() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var home = householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var away = householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var elsewhere =
        householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var kai =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    var ollie =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    var pending =
        shareRepository.saveAndFlush(shareRequest(kai.getId(), away.getId(), now.plusSeconds(60)));
    shareRepository.saveAndFlush(shareRequest(ollie.getId(), away.getId(), now.minusSeconds(1)));
    shareRepository.saveAndFlush(shareRequest(kai.getId(), elsewhere.getId(), now.plusSeconds(60)));

    var found = shareRepository.findPendingShareRequestIdsInto(away.getId(), now);

    assertThat(found).containsExactly(pending.getId());
  }

  @Test
  @DisplayName(
      "Should count the shares the filter keeps into each Household when asked for several")
  void shouldCountTheSharesTheFilterKeepsIntoEachHouseholdWhenAskedForSeveral() {
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var home = householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var away = householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var quiet =
        householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var unasked =
        householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var first =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    var second =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(home.getId()).build());
    shareRepository.saveAndFlush(shareRequest(first.getId(), home.getId(), now.plusSeconds(60)));
    shareRepository.saveAndFlush(shareRequest(second.getId(), home.getId(), now.plusSeconds(60)));
    shareRepository.saveAndFlush(shareRequest(first.getId(), away.getId(), now.plusSeconds(60)));
    shareRepository.saveAndFlush(shareRequest(second.getId(), away.getId(), now.minusSeconds(1)));
    shareRepository.saveAndFlush(shareRequest(first.getId(), unasked.getId(), now.plusSeconds(60)));

    var counts =
        shareRepository.countIntoHouseholds(
            Set.of(home.getId(), away.getId(), quiet.getId()),
            new ShareStatusFilter(Set.of(ProfileShareStatus.PENDING), now));

    assertThat(counts).containsExactlyInAnyOrderEntriesOf(Map.of(home.getId(), 2, away.getId(), 1));
  }

  private ProfileShareStatus statusOf(ProfileHouseholdShare share) {
    return shareRepository.findByIdAndReloadFromDatabase(share.getId()).orElseThrow().getStatus();
  }

  private static ProfileHouseholdShare shareRequest(
      UUID profileId, UUID householdId, Instant expiresAt) {
    return ProfileHouseholdShare.builder()
        .profileId(profileId)
        .householdId(householdId)
        .status(ProfileShareStatus.PENDING)
        .expiresAt(expiresAt)
        .build();
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  @DisplayName("Should preserve an expired share request when its requester loses management")
  void shouldPreserveExpiredShareRequestWhenItsRequesterLosesManagement() {
    var requester = authTestSupport.createAdminIdentity();
    var recipient = authTestSupport.createAdminIdentity();
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var expiredShareRequest =
        shareRepository.saveAndFlush(
            ProfileHouseholdShare.builder()
                .profileId(requester.profile().getId())
                .householdId(recipient.household().getId())
                .status(ProfileShareStatus.PENDING)
                .requestedByAccountId(requester.account().getId())
                .expiresAt(now.minusSeconds(1))
                .build());

    try {
      transactions.executeWithoutResult(_ ->
          shareRepository.invalidatePendingByProfileIdAndRequesterAccountId(
              requester.profile().getId(), requester.account().getId(), "requester left", now));

      assertThat(shareRepository.findById(expiredShareRequest.getId()).orElseThrow())
          .satisfies(shareRequest -> {
            assertThat(shareRequest.getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
            assertThat(shareRequest.getDecidedAt()).isEqualTo(now);
            assertThat(shareRequest.getInvalidationReason()).isEmpty();
          });
    } finally {
      shareRepository.deleteById(expiredShareRequest.getId());
      authTestSupport.deleteIdentity(recipient);
      authTestSupport.deleteIdentity(requester);
    }
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  @DisplayName("Should withdraw no share request when its time has run out")
  void shouldWithdrawNoShareRequestWhenItsTimeHasRunOut() {
    var requester = authTestSupport.createAdminIdentity();
    var recipient = authTestSupport.createAdminIdentity();
    var now = Instant.parse("2026-08-21T12:00:00Z");
    var expiredShareRequest =
        shareRepository.saveAndFlush(
            ProfileHouseholdShare.builder()
                .profileId(requester.profile().getId())
                .householdId(recipient.household().getId())
                .status(ProfileShareStatus.PENDING)
                .requestedByAccountId(requester.account().getId())
                .expiresAt(now)
                .build());

    try {
      var withdrawn =
          transactions.execute(_ ->
              shareRepository.tryInvalidatePending(
                  expiredShareRequest.getId(), "sender lost the right to send it", now));

      assertThat(withdrawn).isEmpty();
      assertThat(shareRepository.findById(expiredShareRequest.getId()).orElseThrow().getStatus())
          .isEqualTo(ProfileShareStatus.PENDING);
    } finally {
      shareRepository.deleteById(expiredShareRequest.getId());
      authTestSupport.deleteIdentity(recipient);
      authTestSupport.deleteIdentity(requester);
    }
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  @DisplayName("Should create one structural home Share when two writers race")
  void shouldCreateOneStructuralHomeShareWhenTwoWritersRace() throws Exception {
    var manager = authTestSupport.createAdminIdentity();
    try {
      var ids = createProfileHouseholdIds(manager);
      var failures = Collections.synchronizedList(new ArrayList<Throwable>());
      installMembershipShareInsertBarrier(ids);

      try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
          var insertBarrier = holdMembershipShareInsertBarrier()) {
        var first = executor.submit(() -> ensureMembershipShare(ids, failures));
        var second = executor.submit(() -> ensureMembershipShare(ids, failures));
        var blockerPid = backendPid(insertBarrier);
        try {
          await()
              .atMost(Duration.ofSeconds(5))
              .until(() -> blockedConnectionCount(blockerPid) == 2);
        } finally {
          insertBarrier.rollback();
        }

        first.get(5, TimeUnit.SECONDS);
        second.get(5, TimeUnit.SECONDS);
      } finally {
        removeMembershipShareInsertBarrier();
      }

      assertThat(failures).isEmpty();
      assertThat(
              shareRepository.findByProfileIdAndHouseholdIdAndStatus(
                  ids.profileId(), ids.householdId(), ProfileShareStatus.ACTIVE))
          .isPresent()
          .get()
          .extracting(ProfileHouseholdShare::isStructural)
          .isEqualTo(true);
      assertThat(shareRepository.findByProfileId(ids.profileId()))
          .filteredOn(share -> share.getStatus() == ProfileShareStatus.ACTIVE)
          .hasSize(1);
    } finally {
      authTestSupport.deleteIdentity(manager);
    }
  }

  private ProfileHouseholdIds createProfileHouseholdIds(AuthTestSupport.TestIdentity manager) {
    return transactions.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(manager.household().getId())
                  .build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .profileId(profile.getId())
              .accountId(manager.account().getId())
              .build());
      return new ProfileHouseholdIds(profile.getId(), manager.household().getId());
    });
  }

  private void ensureMembershipShare(ProfileHouseholdIds ids, List<Throwable> failures) {
    try {
      transactions.executeWithoutResult(_ ->
          shareRepository.ensureActiveMembershipShare(
              ids.profileId(), ids.householdId(), Instant.now()));
    } catch (Throwable failure) {
      failures.add(failure);
    }
  }

  private void installMembershipShareInsertBarrier(ProfileHouseholdIds ids) throws Exception {
    removeMembershipShareInsertBarrier();
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      statement.execute(
          """
          CREATE FUNCTION block_membership_share_insert()
              RETURNS TRIGGER
              LANGUAGE plpgsql
          AS $$
          BEGIN
              PERFORM pg_advisory_xact_lock(
                  hashtextextended('test-membership-share-insert', 0));
              RETURN NEW;
          END;
          $$
          """);
      statement.execute(
          """
          CREATE TRIGGER block_membership_share_insert
          BEFORE INSERT ON profile_household_share
          FOR EACH ROW
          WHEN (NEW.profile_id = '%s'::uuid AND NEW.household_id = '%s'::uuid)
          EXECUTE FUNCTION block_membership_share_insert()
          """
              .formatted(ids.profileId(), ids.householdId()));
    }
  }

  private Connection holdMembershipShareInsertBarrier() throws Exception {
    var connection = dataSource.getConnection();
    connection.setAutoCommit(false);
    try (var statement = connection.createStatement()) {
      statement
          .executeQuery(
              """
              SELECT pg_advisory_xact_lock(
                  hashtextextended('test-membership-share-insert', 0))
              """)
          .close();
    } catch (Exception failure) {
      connection.close();
      throw failure;
    }

    return connection;
  }

  private void removeMembershipShareInsertBarrier() throws Exception {
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      statement.execute(
          "DROP TRIGGER IF EXISTS block_membership_share_insert ON profile_household_share");
      statement.execute("DROP FUNCTION IF EXISTS block_membership_share_insert()");
    }
  }

  private int blockedConnectionCount(int blockerPid) {
    try (var connection = dataSource.getConnection();
        var statement =
            connection.prepareStatement(
                """
                SELECT count(*)
                FROM pg_stat_activity
                WHERE ? = ANY(pg_blocking_pids(pid))
                """)) {
      statement.setInt(1, blockerPid);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    } catch (Exception failure) {
      throw new AssertionError("could not inspect PostgreSQL lock state", failure);
    }
  }

  private static int backendPid(Connection connection) {
    try (var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT pg_backend_pid()")) {
      result.next();
      return result.getInt(1);
    } catch (Exception failure) {
      throw new AssertionError("could not identify PostgreSQL connection", failure);
    }
  }

  private record ProfileHouseholdIds(UUID profileId, UUID householdId) {}
}
