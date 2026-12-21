package com.streamarr.server.services.auth;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitLatch;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.exceptions.TooManyLoginAttemptsException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.CredentialAttemptRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

@Tag("IntegrationTest")
@DisplayName("Credential Admission Concurrency Tests")
class CredentialAdmissionConcurrencyIT extends AbstractIntegrationTest {
  private static final String RESERVATION_INSERT = "insert into %credential_attempt%";
  private static final String TARGET_LOCK = "%pg_advisory_xact_lock%";
  private static final String RETENTION_DELETE = "delete from %credential_attempt%";

  @Autowired private AuthTestSupport fixtures;
  @Autowired private LoginService login;
  @Autowired private PasswordResetService resets;
  @Autowired private RecoveryCodeService recoveryCodes;
  @Autowired private LoginCompletionService completion;
  @Autowired private UserAccountRepository accounts;
  @Autowired private AuthSessionRepository sessions;
  @Autowired private CredentialAttemptRepository attempts;
  @Autowired private CredentialAttemptRetentionSweeper retentionSweeper;
  @Autowired private PasswordEncoder encoder;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;
  private UserAccount account;

  private final CredentialAttemptSource recoverySource = new CredentialAttemptSource();

  @AfterEach
  void deleteAccount() {
    recoverySource.deleteAttempts(jdbc);
    if (account != null) {
      jdbc.update("DELETE FROM credential_attempt WHERE account_id = ?", account.getId());
      fixtures.deleteAccount(account.getId());
    }
  }

  @Test
  @DisplayName(
      "Should admit one login when two instances contend for the last attempt slot during the"
          + " retention sweep")
  void shouldAdmitOneLoginWhenTwoInstancesContendForLastAttemptSlotDuringRetentionSweep()
      throws Exception {
    account = fixtures.createAccount();
    var wrong = command("wrong");
    for (var i = 0; i < 4; i++) {
      assertThatThrownBy(() -> login.login(wrong)).isInstanceOf(InvalidCredentialsException.class);
    }

    var failedIds =
        jdbc.queryForList(
            "SELECT id FROM credential_attempt WHERE account_id = ?", UUID.class, account.getId());
    var admittedOrBlocked = new CountDownLatch(2);
    var releaseVerification = new CountDownLatch(1);
    var probe = new PausedPasswordEncoder(encoder, admittedOrBlocked, releaseVerification);
    var first = instance(probe);
    var second = instance(probe);
    var correct = command(fixtures.password());

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      try (var statement = holder.createStatement()) {
        // SHARE permits history reads but parks the insert before it can consume the final slot.
        statement.execute("LOCK TABLE credential_attempt IN SHARE MODE");
      }

      var holderPid = backendPid(holder);
      // The scheduled sweep can fire while the lock is held, and its DELETE queues behind it too.
      // At least one: the scheduled run may queue beside this one.
      var sweep = executor.submit(retentionSweeper::deleteExpiredAttempts);
      await()
          .atMost(Duration.ofSeconds(5))
          .until(() -> waitersBehind(jdbc, holderPid, RETENTION_DELETE) >= 1);
      var one = executor.submit(() -> tryLogin(first, correct, admittedOrBlocked));
      var two = executor.submit(() -> tryLogin(second, correct, admittedOrBlocked));
      try {
        // Release before the contenders' two-second lock timeout ends either wait.
        await().atMost(Duration.ofSeconds(5)).until(() -> contendersParked(holderPid));
        holder.rollback();
        awaitLatch(admittedOrBlocked);
        assertThat(
                jdbc.queryForObject(
                    "SELECT count(*) FROM credential_attempt WHERE account_id = ?",
                    Integer.class,
                    account.getId()))
            .isEqualTo(5);
        assertThat(
                jdbc.queryForObject(
                    "SELECT count(*) FROM credential_attempt WHERE account_id = ? AND result IS NULL",
                    Integer.class,
                    account.getId()))
            .isEqualTo(1);
      } finally {
        holder.rollback();
        releaseVerification.countDown();
      }

      assertThat(one.get(10, TimeUnit.SECONDS)).isNotEqualTo(two.get(10, TimeUnit.SECONDS));
      sweep.get(10, TimeUnit.SECONDS);
    }

    assertThat(sessions.findByAccountId(account.getId())).hasSize(1);
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM credential_attempt WHERE account_id = ?",
                UUID.class,
                account.getId()))
        .hasSize(5)
        .containsAll(failedIds);
    assertThat(
            jdbc.queryForList(
                "SELECT result::text FROM credential_attempt WHERE account_id = ? ORDER BY attempted_at",
                String.class,
                account.getId()))
        .containsExactly("FAILED", "FAILED", "FAILED", "FAILED", "SUCCEEDED");
  }

  private boolean contendersParked(int holderPid) {
    return waitersBehind(jdbc, holderPid, RESERVATION_INSERT) == 1
        && waitersBehind(jdbc, holderPid, TARGET_LOCK) == 1;
  }

  private LoginService instance(PasswordEncoder passwordEncoder) {
    return new LoginService(
        accounts,
        completion,
        passwordEncoder,
        new CredentialAttemptGate(attempts, new StandardCredentialAttemptPolicyProvider()),
        new PasswordTimingEqualizer(passwordEncoder));
  }

  private LoginCommand command(String password) {
    return LoginCommand.builder()
        .email(account.getEmail())
        .password(password)
        .deviceName("contender")
        .ipAddress("192.0.2.37")
        .build();
  }

  private static boolean tryLogin(
      LoginService service, LoginCommand command, CountDownLatch admittedOrBlocked) {
    try {
      service.login(command);
      return true;
    } catch (TooManyLoginAttemptsException _) {
      admittedOrBlocked.countDown();
      return false;
    }
  }

  private record PausedPasswordEncoder(
      PasswordEncoder delegate, CountDownLatch admittedOrBlocked, CountDownLatch release)
      implements PasswordEncoder {
    @Override
    public String encode(CharSequence rawPassword) {
      return delegate.encode(rawPassword);
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      admittedOrBlocked.countDown();
      awaitLatch(release);
      return delegate.matches(rawPassword, encodedPassword);
    }
  }

  @Test
  @DisplayName("Should admit one password check when two instances present the same recovery proof")
  void shouldAdmitOnePasswordCheckWhenTwoInstancesPresentSameRecoveryProof() throws Exception {
    var identity = fixtures.createIdentity();
    account = identity.account();
    var code =
        recoveryCodes.replace(
            fixtures.identityOf(identity),
            ReauthenticationCommand.builder()
                .password(fixtures.password())
                .ipAddress(recoverySource.address())
                .build());
    var result =
        resets.recover(
            RedeemPasswordResetCommand.builder()
                .code(code)
                .newPassword("new password")
                .ipAddress(recoverySource.address())
                .build());
    var wrong = command("wrong");
    for (var i = 0; i < 5; i++) {
      assertThatThrownBy(() -> login.login(wrong)).isInstanceOf(InvalidCredentialsException.class);
    }

    var request =
        LoginCommand.builder()
            .email(account.getEmail())
            .password("new password")
            .loginProof(result.loginProof())
            .ipAddress(recoverySource.address())
            .build();
    var admittedOrBlocked = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    var probe = new PausedPasswordEncoder(encoder, admittedOrBlocked, release);
    var first = instance(probe);
    var second = instance(probe);
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var one = executor.submit(() -> tryLogin(first, request, admittedOrBlocked));
      var two = executor.submit(() -> tryLogin(second, request, admittedOrBlocked));
      try {
        awaitLatch(admittedOrBlocked);
      } finally {
        release.countDown();
      }

      assertThat(List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)))
          .as("one protected login succeeds and the other is throttled")
          .containsExactlyInAnyOrder(true, false);
    }
  }
}
