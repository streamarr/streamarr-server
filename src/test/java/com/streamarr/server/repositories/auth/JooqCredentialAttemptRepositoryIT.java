package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.CredentialAttemptAdmission;
import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialAttemptPolicy;
import com.streamarr.server.domain.auth.CredentialAttemptReservation;
import com.streamarr.server.domain.auth.CredentialAttemptResult;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.exceptions.CredentialAttemptNotPendingException;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.exceptions.TooManyLoginAttemptsException;
import com.streamarr.server.repositories.PostgresTransactionLocks;
import com.streamarr.server.services.auth.LoginCommand;
import com.streamarr.server.services.auth.LoginService;
import com.streamarr.server.services.auth.PasswordResetService;
import com.streamarr.server.services.auth.ReauthenticationCommand;
import com.streamarr.server.services.auth.RecoveryCodeService;
import com.streamarr.server.services.auth.RedeemPasswordResetCommand;
import com.streamarr.server.services.auth.StandardCredentialAttemptPolicyProvider;
import com.streamarr.server.support.AuthTestSupport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("jOOQ Credential Attempt Repository Integration Tests")
@Import(JooqCredentialAttemptRepositoryIT.ClockConfiguration.class)
class JooqCredentialAttemptRepositoryIT extends AbstractIntegrationTest {

  private static final Instant NOW = Instant.parse("2026-08-26T12:00:00Z");
  private static final String IP_ADDRESS = "192.0.2.16";
  private static final CredentialAttemptPolicy LIMITED_POLICY =
      new StandardCredentialAttemptPolicyProvider()
          .policyFor(CredentialKind.ACCOUNT_PASSWORD_VERIFICATION);

  @Autowired private CredentialAttemptRepository repository;
  @Autowired private AuthTestSupport identities;
  @Autowired private RecoveryCodeService recoveryCodes;
  @Autowired private PasswordResetService passwordReset;
  @Autowired private LoginService login;
  @Autowired private TestCredentialAttemptClock journalClock;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private PostgresTransactionLocks transactionLocks;
  @Autowired private TransactionTemplate transactionTemplate;

  @AfterEach
  void deleteAttempts() {
    jdbcTemplate.update("DELETE FROM credential_attempt WHERE host(ip_address) = ?", IP_ADDRESS);
  }

  @Test
  @DisplayName("Should begin a full lockout when the fifth failure completes")
  void shouldBeginAFullLockoutWhenTheFifthFailureCompletes() {
    var metadata = resolvedTarget();

    for (var failure = 0; failure < 5; failure++) {
      var reservation = reserve(metadata, NOW.plusSeconds(failure));
      completeAt(reservation, CredentialAttemptResult.FAILED, NOW.plusSeconds(failure));
    }

    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(5)))
        .isEqualTo(new CredentialAttemptAdmission.Blocked(Duration.ofMinutes(15).minusSeconds(1)));
    assertThat(attemptCount()).isEqualTo(5);
  }

  @Test
  @DisplayName("Should reset failure sequence when verification succeeds")
  void shouldResetFailureSequenceWhenVerificationSucceeds() {
    var metadata = resolvedTarget();
    completeFailures(metadata, NOW, 4);
    var success = reserve(metadata, NOW.plusSeconds(4));
    completeAt(success, CredentialAttemptResult.SUCCEEDED, NOW.plusSeconds(4));

    completeFailures(metadata, NOW.plusSeconds(5), 4);

    // Four failures since the success still admit; only failures after the success count, so
    // the fifth of them is the one that begins the lockout.
    var fifthSinceSuccess = reserve(metadata, NOW.plusSeconds(9));
    completeAt(fifthSinceSuccess, CredentialAttemptResult.FAILED, NOW.plusSeconds(9));
    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(10)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
  }

  @Test
  @DisplayName("Should keep earlier failures when a saved recovery code check is cancelled")
  void shouldKeepEarlierFailuresWhenASavedRecoveryCodeCheckIsCancelled() {
    var target =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.RECOVERY_CODE)
            .credentialId(UUID.randomUUID())
            .ipAddress(IP_ADDRESS)
            .build();
    var policy = new StandardCredentialAttemptPolicyProvider().policyFor(target.kind());
    completeFailures(target, NOW, 4);
    var cancelledAt = NOW.plusSeconds(4);
    completeAt(reserve(target, cancelledAt), CredentialAttemptResult.CANCELLED, cancelledAt);

    var fifthFailureAt = NOW.plusSeconds(5);
    var retry = reserve(target, fifthFailureAt);
    completeAt(retry, CredentialAttemptResult.FAILED, fifthFailureAt);

    assertThat(admit(target, policy, fifthFailureAt))
        .isEqualTo(new CredentialAttemptAdmission.Blocked(Duration.ofMinutes(15)));
  }

  @Test
  @DisplayName("Should admit attempt when completed lockout expires")
  void shouldAdmitAttemptWhenCompletedLockoutExpires() {
    var metadata = resolvedTarget();
    completeFailures(metadata, NOW, 5);

    assertThat(admit(metadata, LIMITED_POLICY, NOW.plus(Duration.ofMinutes(15)).plusSeconds(4)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should admit an attempt exactly when the failure window closes")
  void shouldAdmitAnAttemptExactlyWhenTheFailureWindowCloses() {
    var metadata = resolvedTarget();
    for (var failure = 0; failure < 5; failure++) {
      completeAt(reserve(metadata, NOW), CredentialAttemptResult.FAILED, NOW);
    }

    // The lockout and the window both end here; a client retrying at Retry-After is admitted.
    assertThat(admit(metadata, LIMITED_POLICY, NOW.plus(Duration.ofMinutes(15))))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should hold a slot for a pending reservation when it is fresh")
  void shouldHoldSlotForPendingReservationWhenItIsFresh() {
    var metadata = resolvedTarget();
    for (var pending = 0; pending < 5; pending++) {
      reserve(metadata, NOW);
    }

    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(1)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
    assertThat(admit(metadata, LIMITED_POLICY, NOW.plus(Duration.ofMinutes(5)).minusSeconds(1)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
  }

  @Test
  @DisplayName("Should free the slot when a pending reservation is five minutes old")
  void shouldFreeSlotWhenPendingReservationIsFiveMinutesOld() {
    var metadata = resolvedTarget();
    for (var pending = 0; pending < 5; pending++) {
      reserve(metadata, NOW);
    }

    assertThat(admit(metadata, LIMITED_POLICY, NOW.plus(Duration.ofMinutes(5))))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should count pending reservations when later attempt succeeds")
  void shouldCountPendingReservationsWhenLaterAttemptSucceeds() {
    var metadata = resolvedTarget();
    for (var pending = 0; pending < 4; pending++) {
      reserve(metadata, NOW);
    }

    var success = reserve(metadata, NOW.plusSeconds(1));
    completeAt(success, CredentialAttemptResult.SUCCEEDED, NOW.plusSeconds(1));

    // The four in-flight verifications may still fail after the success; they hold their slots.
    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(2)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(2)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
  }

  @Test
  @DisplayName("Should not lock out when five failures span more than the window")
  void shouldNotLockOutWhenFiveFailuresSpanMoreThanTheWindow() {
    var metadata = resolvedTarget();
    completeFailures(metadata, NOW, 4);
    var late = NOW.plus(Duration.ofMinutes(16));
    completeAt(reserve(metadata, late), CredentialAttemptResult.FAILED, late);

    assertThat(admit(metadata, LIMITED_POLICY, late.plusSeconds(1)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName(
      "Should measure the lockout from the fifth failure's completion when completion lags its reservation")
  void shouldMeasureLockoutFromFifthFailuresCompletionWhenCompletionLagsReservation() {
    var metadata = resolvedTarget();
    var reservations = IntStream.range(0, 5).mapToObj(_ -> reserve(metadata, NOW)).toList();
    var completedAt = NOW.plusSeconds(30);
    reservations.forEach(
        reservation -> completeAt(reservation, CredentialAttemptResult.FAILED, completedAt));
    var lockoutEnd = completedAt.plus(Duration.ofMinutes(15));

    assertThat(admit(metadata, LIMITED_POLICY, lockoutEnd.minusSeconds(1)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
    assertThat(admit(metadata, LIMITED_POLICY, lockoutEnd))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should keep PIN failure sequences separate when Profiles share an Account")
  void shouldKeepPinFailureSequencesSeparateWhenProfilesShareAnAccount() {
    var accountId = UUID.randomUUID();
    var firstProfile = pinMetadata(accountId, UUID.randomUUID());
    var secondProfile = pinMetadata(accountId, UUID.randomUUID());
    completeFailures(firstProfile, NOW, 5);

    assertThat(admit(firstProfile, LIMITED_POLICY, NOW.plusSeconds(5)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
    assertThat(admit(secondProfile, LIMITED_POLICY, NOW.plusSeconds(5)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should keep a Profile locked when another Profile's PIN verification succeeds")
  void shouldKeepProfileLockedWhenAnotherProfilesPinVerificationSucceeds() {
    var accountId = UUID.randomUUID();
    var lockedProfile = pinMetadata(accountId, UUID.randomUUID());
    var siblingProfile = pinMetadata(accountId, UUID.randomUUID());
    completeFailures(lockedProfile, NOW, 5);

    var siblingSuccess = reserve(siblingProfile, NOW.plusSeconds(6));
    completeAt(siblingSuccess, CredentialAttemptResult.SUCCEEDED, NOW.plusSeconds(6));

    assertThat(admit(lockedProfile, LIMITED_POLICY, NOW.plusSeconds(7)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
  }

  @Test
  @DisplayName("Should keep login failures out of password verification when they share an Account")
  void shouldKeepLoginFailuresOutOfPasswordVerificationWhenTheyShareAnAccount() {
    var accountId = UUID.randomUUID();
    completeFailures(loginMetadata(accountId), NOW, 5);
    var passwordVerification =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.ACCOUNT_PASSWORD_VERIFICATION)
            .accountId(accountId)
            .ipAddress(IP_ADDRESS)
            .build();

    assertThat(admit(passwordVerification, LIMITED_POLICY, NOW.plusSeconds(8)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should keep the journal row when the caller's transaction rolls back")
  void shouldKeepTheJournalRowWhenTheCallersTransactionRollsBack() {
    var metadata = resolvedTarget();

    transactionTemplate.executeWithoutResult(status -> {
      reserve(metadata, NOW);
      status.setRollbackOnly();
    });

    assertThat(attemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should record every attempt without rejecting when the policy is unlimited")
  void shouldRecordEveryAttemptWithoutRejectingWhenPolicyIsUnlimited() {
    var metadata = resolvedTarget();
    var policy = new CredentialAttemptPolicy.Unlimited();

    for (var attempt = 0; attempt < 20; attempt++) {
      assertThat(admit(metadata, policy, NOW))
          .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
    }

    assertThat(attemptCount()).isEqualTo(20);
  }

  @Test
  @DisplayName("Should record every attempt without throttling when the target is unresolved")
  void shouldRecordEveryAttemptWithoutThrottlingWhenTargetIsUnresolved() {
    var metadata =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.PASSWORD_RESET_CODE)
            .ipAddress(IP_ADDRESS)
            .build();

    for (var attempt = 0; attempt < 20; attempt++) {
      var reservation = reserve(metadata, NOW);
      completeAt(reservation, CredentialAttemptResult.FAILED, NOW);
    }

    assertThat(attemptCount()).isEqualTo(20);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(CredentialKind.class)
  @DisplayName(
      "Should serve every admission query from the target indexes when sequential scans are disabled")
  void shouldServeEveryAdmissionQueryFromTheTargetIndexesWhenSequentialScansAreDisabled(
      CredentialKind kind) {
    var statements = new ArrayList<String>();
    var recordingListener =
        new ExecuteListener() {
          @Override
          public void executeStart(ExecuteContext context) {
            if (context.query() != null) {
              statements.add(context.dsl().renderInlined(context.query()));
            }
          }
        };

    var recording =
        DSL.using(
            dsl.configuration().derive(new DefaultExecuteListenerProvider(recordingListener)));
    var builder = CredentialAttemptMetadata.builder().kind(kind).ipAddress(IP_ADDRESS);
    var indexColumn =
        switch (kind) {
          case ACCOUNT_LOGIN, ACCOUNT_PASSWORD_VERIFICATION, DEVICE_PAIRING_CODE -> {
            builder.accountId(UUID.randomUUID());
            yield "account_id";
          }

          case PROFILE_PIN -> {
            builder.accountId(UUID.randomUUID()).profileId(UUID.randomUUID());
            yield "profile_id";
          }

          case ACCOUNT_INVITATION_CODE,
              PASSWORD_RESET_CODE,
              RECOVERY_CODE,
              PROFILE_MANAGER_INVITATION_CODE -> {
            builder.credentialId(UUID.randomUUID());
            yield "credential_id";
          }
        };

    var metadata = builder.build();
    var policy = new StandardCredentialAttemptPolicyProvider().policyFor(kind);
    transactionTemplate.executeWithoutResult(_ -> {
      var journal = new JooqCredentialAttemptRepository(recording, transactionLocks, journalClock);
      journal.reserve(metadata, policy, null);
      if (kind == CredentialKind.ACCOUNT_LOGIN) {
        journal.reserve(revisedPassword(), policy, null);
        journal.reserve(knownClientOf(revisedPassword()), policy, null);
      }
    });

    var admissionQueries =
        statements.stream()
            .filter(sql -> sql.toLowerCase(Locale.ROOT).startsWith("select"))
            .filter(sql -> sql.contains("credential_attempt"))
            .toList();
    assertThat(admissionQueries).isNotEmpty();
    transactionTemplate.executeWithoutResult(transaction -> {
      transaction.setRollbackOnly();
      fillJournalWithRecentAttempts();
      jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
      for (var sql : admissionQueries) {
        var plan = String.join("\n", jdbcTemplate.queryForList("EXPLAIN " + sql, String.class));
        assertThat(plan)
            .as(sql)
            .doesNotContain("Seq Scan")
            .containsPattern("Index Cond: \\(.*" + indexColumn + " = ")
            .containsPattern("Index Cond: \\(.*known_client_id ");
      }
    });
  }

  // With few rows, every index costs the same and PostgreSQL may read any of them.
  private void fillJournalWithRecentAttempts() {
    jdbcTemplate.update(
        """
        INSERT INTO credential_attempt
            (id, credential_kind, account_id, ip_address, attempted_at, completed_at, result)
        SELECT gen_random_uuid(), 'ACCOUNT_LOGIN', gen_random_uuid(), ?::inet, ?::timestamptz,
               completion.completed_at, completion.result
          FROM generate_series(1, 1000),
               (VALUES (NULL::timestamptz, NULL::credential_attempt_result),
                       (?::timestamptz, 'FAILED')) AS completion (completed_at, result)
        """,
        IP_ADDRESS,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    jdbcTemplate.execute("ANALYZE credential_attempt");
  }

  @Test
  @DisplayName("Should refuse completion when reservation is no longer pending")
  void shouldRefuseCompletionWhenReservationIsNoLongerPending() {
    var metadata = resolvedTarget();
    var reservation = reserve(metadata, NOW);
    completeAt(reservation, CredentialAttemptResult.FAILED, NOW);

    assertThatThrownBy(() -> completeAt(reservation, CredentialAttemptResult.SUCCEEDED, NOW))
        .isInstanceOf(CredentialAttemptNotPendingException.class);
  }

  @Test
  @DisplayName("Should complete at the reservation instant when the clock stepped backwards")
  void shouldCompleteAtTheReservationInstantWhenTheClockSteppedBackwards() {
    var metadata = resolvedTarget();
    var reservation = reserve(metadata, NOW);

    completeAt(reservation, CredentialAttemptResult.FAILED, NOW.minusSeconds(1));

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT completed_at = attempted_at FROM credential_attempt WHERE id = ?",
                Boolean.class,
                reservation.id()))
        .isTrue();
  }

  @ParameterizedTest(name = "outcome={0}")
  @ValueSource(strings = {"PENDING", "SUCCEEDED", "FAILED"})
  @DisplayName("Should remove only older attempts when the cutoff is thirty days")
  void shouldRemoveOnlyOlderAttemptsWhenCutoffIsThirtyDays(String outcome) {
    var metadata = resolvedTarget();
    var older = reserve(metadata, NOW.minus(Duration.ofDays(30)).minusSeconds(1));
    var boundary = reserve(metadata, NOW.minus(Duration.ofDays(30)));
    if (!outcome.equals("PENDING")) {
      completeAt(
          older,
          CredentialAttemptResult.valueOf(outcome),
          NOW.minus(Duration.ofDays(30)).minusSeconds(1));
      completeAt(
          boundary, CredentialAttemptResult.valueOf(outcome), NOW.minus(Duration.ofDays(30)));
    }

    assertThat(repository.deleteAttemptedBefore(NOW.minus(Duration.ofDays(30)))).isEqualTo(1);
    assertThat(
            jdbcTemplate
                .queryForObject(
                    "SELECT attempted_at FROM credential_attempt WHERE host(ip_address) = ?",
                    OffsetDateTime.class,
                    IP_ADDRESS)
                .toInstant())
        .isEqualTo(NOW.minus(Duration.ofDays(30)));
  }

  private static CredentialAttemptMetadata resolvedTarget() {
    return loginMetadata(UUID.randomUUID());
  }

  private static CredentialAttemptMetadata loginMetadata(UUID accountId) {
    return CredentialAttemptMetadata.builder()
        .kind(CredentialKind.ACCOUNT_LOGIN)
        .accountId(accountId)
        .ipAddress(IP_ADDRESS)
        .build();
  }

  private static CredentialAttemptMetadata pinMetadata(UUID accountId, UUID profileId) {
    return CredentialAttemptMetadata.builder()
        .kind(CredentialKind.PROFILE_PIN)
        .accountId(accountId)
        .profileId(profileId)
        .ipAddress(IP_ADDRESS)
        .build();
  }

  private CredentialAttemptAdmission admit(
      CredentialAttemptMetadata metadata, CredentialAttemptPolicy policy, Instant attemptedAt) {
    journalClock.set(attemptedAt);
    return repository.reserve(metadata, policy, null);
  }

  private void completeAt(
      CredentialAttemptReservation reservation,
      CredentialAttemptResult result,
      Instant completedAt) {
    journalClock.set(completedAt);
    repository.complete(reservation, result);
  }

  private CredentialAttemptReservation reserve(
      CredentialAttemptMetadata metadata, Instant attemptedAt) {
    return switch (admit(metadata, LIMITED_POLICY, attemptedAt)) {
      case CredentialAttemptAdmission.Reserved(var reservation) -> reservation;
      case CredentialAttemptAdmission.Blocked _ -> throw new AssertionError("attempt was blocked");
    };
  }

  private void completeFailures(
      CredentialAttemptMetadata metadata, Instant firstAttempt, int numberOfFailures) {
    for (var failure = 0; failure < numberOfFailures; failure++) {
      var completedAt = firstAttempt.plusSeconds(failure);
      completeAt(reserve(metadata, completedAt), CredentialAttemptResult.FAILED, completedAt);
    }
  }

  private int attemptCount() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM credential_attempt WHERE host(ip_address) = ?",
        Integer.class,
        IP_ADDRESS);
  }

  @Test
  @DisplayName("Should block the target when the same Account fails from another address")
  void shouldBlockTargetWhenSameAccountFailsFromAnotherAddress() {
    var accountId = UUID.randomUUID();
    completeFailures(loginMetadata(accountId), NOW, 5);
    var fromElsewhere =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.ACCOUNT_LOGIN)
            .accountId(accountId)
            .ipAddress("198.51.100.9")
            .build();

    // The address is observational (ADR 0028): it is never part of the throttle key.
    assertThat(admit(fromElsewhere, LIMITED_POLICY, NOW.plusSeconds(5)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
  }

  @Test
  @DisplayName("Should ignore failure when it completes at latest success instant")
  void shouldIgnoreFailureWhenItCompletesAtLatestSuccessInstant() {
    var metadata = resolvedTarget();
    var success = reserve(metadata, NOW.minusSeconds(1));
    completeAt(success, CredentialAttemptResult.SUCCEEDED, NOW);
    for (var failure = 0; failure < 5; failure++) {
      completeAt(reserve(metadata, NOW), CredentialAttemptResult.FAILED, NOW);
    }

    // The success cutoff also excludes failures completed at the same instant.
    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(1)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should keep the completion when the caller's transaction rolls back")
  void shouldKeepTheCompletionWhenTheCallersTransactionRollsBack() {
    var metadata = resolvedTarget();
    var reservation = reserve(metadata, NOW);

    transactionTemplate.executeWithoutResult(status -> {
      completeAt(reservation, CredentialAttemptResult.FAILED, NOW);
      status.setRollbackOnly();
    });

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT result::text FROM credential_attempt WHERE id = ?",
                String.class,
                reservation.id()))
        .isEqualTo("FAILED");
  }

  @Test
  @DisplayName("Should refuse a result without a completion instant when the row is written")
  void shouldRefuseResultWithoutCompletionInstantWhenRowIsWritten() {
    var reservation = reserve(resolvedTarget(), NOW);
    var reservationId = reservation.id();

    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "UPDATE credential_attempt SET result = 'FAILED' WHERE id = ?", reservationId))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "UPDATE credential_attempt SET completed_at = attempted_at WHERE id = ?",
        "UPDATE credential_attempt SET result = 'FAILED', completed_at = attempted_at - interval '1 second' WHERE id = ?"
      })
  @DisplayName("Should reject invalid completion state when another writer updates the journal")
  void shouldRejectInvalidCompletionStateWhenAnotherWriterUpdatesJournal(String update) {
    var reservation = reserve(resolvedTarget(), NOW);
    var reservationId = reservation.id();
    assertThatThrownBy(() -> jdbcTemplate.update(update, reservationId))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("Should preserve the original retry boundary when blocked requests repeat")
  void shouldPreserveOriginalRetryBoundaryWhenBlockedRequestsRepeat() {
    var metadata = resolvedTarget();
    completeFailures(metadata, NOW, 5);
    for (var seconds : new int[] {30, 60, 899}) {
      assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(seconds)))
          .isEqualTo(new CredentialAttemptAdmission.Blocked(Duration.ofSeconds(904 - seconds)));
      assertThat(attemptCount()).isEqualTo(5);
    }

    assertThat(admit(metadata, LIMITED_POLICY, NOW.plusSeconds(904)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName("Should store only journal metadata when the journal schema is inspected")
  void shouldStoreOnlyJournalMetadataWhenJournalSchemaIsInspected() {
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'credential_attempt'",
                String.class))
        .containsExactlyInAnyOrder(
            "id",
            "credential_kind",
            "account_id",
            "profile_id",
            "credential_id",
            "known_client_id",
            "ip_address",
            "attempted_at",
            "completed_at",
            "result");
  }

  @Test
  @DisplayName("Should keep the address unindexed when the journal is created")
  void shouldKeepTheAddressUnindexedWhenTheJournalIsCreated() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_indexes"
                    + " WHERE tablename = 'credential_attempt' AND indexdef ILIKE '%ip_address%'",
                Integer.class))
        .isZero();
  }

  @TestConfiguration
  static class ClockConfiguration {

    @Bean
    @Primary
    TestCredentialAttemptClock journalClock() {
      return new TestCredentialAttemptClock();
    }
  }

  static class TestCredentialAttemptClock implements CredentialAttemptClock {

    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

    @Override
    public Instant instant() {
      return now.get();
    }

    void set(Instant instant) {
      now.set(instant);
    }
  }

  @ParameterizedTest(name = "At {0} seconds the proof should be accepted: {1}")
  @CsvSource({"299, true", "300, false"})
  @DisplayName("Should enforce the public wait when a recovery proof expires at five minutes")
  void shouldEnforcePublicWaitWhenRecoveryProofExpiresAtFiveMinutes(int seconds, boolean accepted) {
    var identity = identities.createIdentity();
    try {
      journalClock.set(NOW);
      var recovery = recover(identity);
      journalClock.set(NOW.plusSeconds(298));
      var loginRequest = loginDuringWait(identity.account().getEmail());

      journalClock.set(NOW.plusSeconds(seconds));
      var correct = loginRequest.password("replacement").loginProof(recovery.loginProof()).build();
      if (accepted) {
        assertThat(login.login(correct).session().getAccountId())
            .isEqualTo(identity.account().getId());
      } else {
        assertThatThrownBy(() -> login.login(correct))
            .isInstanceOf(TooManyLoginAttemptsException.class);
      }
    } finally {
      identities.deleteIdentity(identity);
    }
  }

  @Test
  @DisplayName(
      "Should admit another login when the oldest of five failures is exactly 24 hours old")
  void shouldAdmitAnotherLoginWhenOldestOfFiveFailuresIsExactly24HoursOld() {
    var target = revisedPassword();
    var dayLater = NOW.plus(Duration.ofDays(1));
    completeFailures(target, NOW, 4);
    completeAt(reserve(target, dayLater), CredentialAttemptResult.FAILED, dayLater);

    var policy =
        new StandardCredentialAttemptPolicyProvider().policyFor(CredentialKind.ACCOUNT_LOGIN);
    assertThat(admit(target, policy, dayLater))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @Test
  @DisplayName(
      "Should finish the thirty-second wait when the oldest login failure ages out during it")
  void shouldFinishThirtySecondWaitWhenOldestLoginFailureAgesOutDuringIt() {
    var target = revisedPassword();
    var dayLater = NOW.plus(Duration.ofDays(1));
    completeFailures(target, NOW, 4);
    var fifth = dayLater.minusSeconds(1);
    completeAt(reserve(target, fifth), CredentialAttemptResult.FAILED, fifth);

    var policy =
        new StandardCredentialAttemptPolicyProvider().policyFor(CredentialKind.ACCOUNT_LOGIN);
    assertThat(admit(target, policy, dayLater.plusSeconds(1)))
        .isEqualTo(new CredentialAttemptAdmission.Blocked(Duration.ofSeconds(28)));
    assertThat(admit(target, policy, fifth.plusSeconds(30)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  private static CredentialAttemptMetadata revisedPassword() {
    return CredentialAttemptMetadata.builder()
        .kind(CredentialKind.ACCOUNT_LOGIN)
        .accountId(UUID.randomUUID())
        .credentialId(UUID.randomUUID())
        .ipAddress(IP_ADDRESS)
        .build();
  }

  private static CredentialAttemptMetadata knownClientOf(CredentialAttemptMetadata publicLogin) {
    return CredentialAttemptMetadata.builder()
        .kind(CredentialKind.ACCOUNT_LOGIN)
        .accountId(publicLogin.accountId())
        .credentialId(publicLogin.credentialId())
        .knownClientId(UUID.randomUUID())
        .ipAddress(IP_ADDRESS)
        .build();
  }

  @ParameterizedTest(name = "{0}, then {1}")
  @MethodSource("loginLimitsOfOneAccount")
  @DisplayName("Should admit the other login limit when one limit of the Account is used up")
  void shouldAdmitOtherLoginLimitWhenOneLimitOfAccountIsUsedUp(
      CredentialAttemptMetadata first, CredentialAttemptMetadata other) {
    completeFailures(first, NOW, 5);

    assertThat(admit(first, LIMITED_POLICY, NOW.plusSeconds(5)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
    assertThat(admit(other, LIMITED_POLICY, NOW.plusSeconds(5)))
        .isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  @ParameterizedTest(name = "{0}, then {1}")
  @MethodSource("loginLimitsOfOneAccount")
  @DisplayName("Should clear only its own failures when a login succeeds under one limit")
  void shouldClearOnlyItsOwnFailuresWhenLoginSucceedsUnderOneLimit(
      CredentialAttemptMetadata first, CredentialAttemptMetadata other) {
    completeFailures(first, NOW, 5);
    var succeededAt = NOW.plusSeconds(5);
    completeAt(reserve(other, succeededAt), CredentialAttemptResult.SUCCEEDED, succeededAt);

    assertThat(admit(first, LIMITED_POLICY, NOW.plusSeconds(6)))
        .isInstanceOf(CredentialAttemptAdmission.Blocked.class);
  }

  @ParameterizedTest(name = "{0}, then {1}")
  @MethodSource("loginLimitsOfOneAccount")
  @DisplayName("Should admit the other login limit at once when a login holds one limit's lock")
  void shouldAdmitOtherLoginLimitAtOnceWhenLoginHoldsOneLimitsLock(
      CredentialAttemptMetadata first, CredentialAttemptMetadata other) {
    var holding = reserve(first, NOW);

    // The mutation runs under the first limit's lock, so a shared lock would time this call out.
    var admission = repository.completeWith(holding, () -> admit(other, LIMITED_POLICY, NOW));

    assertThat(admission).isInstanceOf(CredentialAttemptAdmission.Reserved.class);
  }

  private static Stream<Arguments> loginLimitsOfOneAccount() {
    var publicLogin = revisedPassword();
    var knownClient = named("a known client", knownClientOf(publicLogin));
    return Stream.of(
        Arguments.of(named("public login", publicLogin), knownClient),
        Arguments.of(knownClient, named("public login", publicLogin)),
        Arguments.of(knownClient, named("another known client", knownClientOf(publicLogin))));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "UPDATE credential_attempt SET credential_kind = 'ACCOUNT_PASSWORD_VERIFICATION' WHERE id = ?",
        "UPDATE credential_attempt SET account_id = NULL WHERE id = ?",
        "UPDATE credential_attempt SET credential_id = NULL WHERE id = ?"
      })
  @DisplayName("Should refuse a known client when the row is not a login to a known password")
  void shouldRefuseKnownClientWhenRowIsNotLoginToKnownPassword(String update) {
    var reservationId = reserve(knownClientOf(revisedPassword()), NOW).id();

    assertThatThrownBy(() -> jdbcTemplate.update(update, reservationId))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("chk_credential_attempt_known_client");
  }

  @Test
  @DisplayName("Should persist only digests of the new secrets when a saved code is redeemed")
  void shouldPersistOnlyDigestsOfNewSecretsWhenSavedCodeIsRedeemed() throws Exception {
    var identity = identities.createIdentity();
    try {
      var result = recover(identity);
      var row =
          dsl.selectFrom(USER_ACCOUNT)
              .where(USER_ACCOUNT.ID.eq(identity.account().getId()))
              .fetchSingle();
      var parts = result.recoveryCode().split("[.]", 2);
      var sha256 = MessageDigest.getInstance("SHA-256");
      assertThat(row.getRecoveryPublicId()).as("public lookup ID").isEqualTo(parts[0]);
      assertThat(
              MessageDigest.isEqual(
                  row.getRecoveryDigest(),
                  sha256.digest(parts[1].getBytes(StandardCharsets.UTF_8))))
          .as("digest of the saved secret")
          .isTrue();
      assertThat(
              MessageDigest.isEqual(
                  row.getLoginProofDigest(),
                  sha256.digest(result.loginProof().getBytes(StandardCharsets.UTF_8))))
          .as("digest of the short-lived login proof")
          .isTrue();
    } finally {
      identities.deleteIdentity(identity);
    }
  }

  @ParameterizedTest(name = "The other email belongs to an Account: {0}")
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "Should preserve the owner's protected login when the proof accompanies a different email")
  void shouldPreserveOwnersProtectedLoginWhenProofAccompaniesDifferentEmail(boolean known) {
    var owner = identities.createIdentity();
    var other = identities.createIdentity();
    try {
      journalClock.set(NOW);
      var proof = recover(owner).loginProof();
      var email =
          known ? other.account().getEmail() : "missing-" + UUID.randomUUID() + "@example.com";
      var wrongAccount =
          loginDuringWait(email).password(identities.password()).loginProof(proof).build();
      assertThatThrownBy(() -> login.login(wrongAccount))
          .isInstanceOf(TooManyLoginAttemptsException.class);

      var protectedLogin =
          loginDuringWait(owner.account().getEmail())
              .password("replacement")
              .loginProof(proof)
              .build();
      assertThat(login.login(protectedLogin).session().getAccountId())
          .isEqualTo(owner.account().getId());
    } finally {
      identities.deleteIdentity(other);
      identities.deleteIdentity(owner);
    }
  }

  private LoginCommand.LoginCommandBuilder loginDuringWait(String email) {
    var request = LoginCommand.builder().email(email).ipAddress(IP_ADDRESS);
    var wrong = request.password("wrong").build();
    for (var i = 0; i < 5; i++) {
      assertThatThrownBy(() -> login.login(wrong)).isInstanceOf(InvalidCredentialsException.class);
    }

    assertThatThrownBy(() -> login.login(wrong)).isInstanceOf(TooManyLoginAttemptsException.class);
    return request;
  }

  private PasswordResetService.RecoveryResult recover(AuthTestSupport.TestIdentity identity) {
    var original =
        recoveryCodes.replace(
            identities.identityOf(identity),
            ReauthenticationCommand.builder()
                .password(identities.password())
                .ipAddress(IP_ADDRESS)
                .build());
    return passwordReset.recover(
        RedeemPasswordResetCommand.builder()
            .code(original)
            .newPassword("replacement")
            .ipAddress(IP_ADDRESS)
            .build());
  }
}
