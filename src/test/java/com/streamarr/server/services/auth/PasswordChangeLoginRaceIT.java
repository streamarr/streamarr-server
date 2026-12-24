package com.streamarr.server.services.auth;

import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.CredentialAttemptUnavailableException;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.exceptions.InvalidOneTimeCodeException;
import com.streamarr.server.exceptions.TooManyLoginAttemptsException;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupportConfig;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Tag("IntegrationTest")
@DisplayName("Password Change Login Race Integration Tests")
@Import({PasswordChangeLoginRaceIT.PasswordEncoderTestConfig.class, AuthTestSupportConfig.class})
class PasswordChangeLoginRaceIT extends AbstractIntegrationTest {

  @Autowired private LoginService loginService;
  @Autowired private LogoutService logout;
  @Autowired private PasswordResetService passwordReset;
  @Autowired private RecoveryCodeService recoveryCodes;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private PasswordChangeService passwordChangeService;
  @Autowired private RefreshTokenService refreshTokenService;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private AuthSessionRepository authSessionRepository;
  @Autowired private PausingPasswordEncoder passwordEncoder;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;

  private UserAccount account;

  private final CredentialAttemptSource recoverySource = new CredentialAttemptSource();

  @AfterEach
  void deleteAccountAndCascades() {
    recoverySource.deleteAttempts(jdbcTemplate);
    passwordEncoder.reset();
    if (account != null) {
      authTestSupport.deleteAccount(account.getId());
    }
  }

  @Test
  @DisplayName("Should hold no transaction-bound connection when verifying and hashing passwords")
  void shouldHoldNoTransactionBoundConnectionWhenVerifyingAndHashingPasswords() {
    var oldPassword = UUID.randomUUID().toString();
    account =
        authTestSupport.createAccount(
            builder -> builder.passwordHash(passwordEncoder.encode(oldPassword)));
    var caller = refreshTokenService.createSession(account, "password-change-device").session();
    passwordEncoder.observeNextPasswordChange();

    passwordChangeService.changePassword(
        identity(caller.getId()),
        ChangePasswordCommand.builder()
            .currentPassword(oldPassword)
            .newPassword(UUID.randomUUID().toString())
            .ipAddress("192.0.2.30")
            .build());

    assertThat(passwordEncoder.matchObservation()).isEqualTo(TransactionObservation.NONE);
    assertThat(passwordEncoder.encodeObservation()).isEqualTo(TransactionObservation.NONE);
  }

  @Test
  @DisplayName("Should produce exactly one replacement when password changes race")
  void shouldProduceExactlyOneReplacementWhenPasswordChangesRace() throws Exception {
    var oldPassword = UUID.randomUUID().toString();
    account =
        authTestSupport.createAccount(
            builder -> builder.passwordHash(passwordEncoder.encode(oldPassword)));
    var firstCaller = refreshTokenService.createSession(account, "first-device").session();
    var secondCaller = refreshTokenService.createSession(account, "second-device").session();
    passwordEncoder.pauseNextEncodes(2);

    var successes = new ArrayList<PasswordChangeResult>();
    var failures = new ArrayList<Throwable>();
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var first =
          executor.submit(
              () -> changePassword(firstCaller.getId(), oldPassword, UUID.randomUUID().toString()));
      var second =
          executor.submit(() ->
              changePassword(secondCaller.getId(), oldPassword, UUID.randomUUID().toString()));

      passwordEncoder.awaitPasswordHashes();
      passwordEncoder.releasePasswordChanges();
      collect(first, successes, failures);
      collect(second, successes, failures);
    } finally {
      passwordEncoder.releasePasswordChanges();
    }

    assertThat(successes).hasSize(1);
    assertThat(failures).singleElement().isInstanceOf(AuthenticationRequiredException.class);
    assertThat(authSessionRepository.findByAccountId(account.getId()))
        .filteredOn(session -> session.getRevokedAt() == null)
        .singleElement()
        .extracting("id")
        .isEqualTo(successes.getFirst().session().getId());
  }

  @Test
  @DisplayName(
      "Should reject an old-password login when password change completes after verification")
  void shouldRejectOldPasswordLoginWhenPasswordChangeCompletesAfterVerification() throws Exception {
    var oldPassword = UUID.randomUUID().toString();
    var newPassword = UUID.randomUUID().toString();
    account =
        authTestSupport.createAccount(
            builder -> builder.passwordHash(passwordEncoder.encode(oldPassword)));
    var caller = refreshTokenService.createSession(account, "password-change-device").session();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var login =
          executor.submit(() -> {
            passwordEncoder.pauseAfterNextSuccessfulMatch();
            return loginService.login(
                LoginCommand.builder()
                    .email(account.getEmail())
                    .password(oldPassword)
                    .deviceName("racing-login-device")
                    .ipAddress("127.0.0.1")
                    .build());
          });

      passwordEncoder.awaitLoginVerified();

      var passwordChange =
          passwordChangeService.changePassword(
              identity(caller.getId()),
              ChangePasswordCommand.builder()
                  .currentPassword(oldPassword)
                  .newPassword(newPassword)
                  .ipAddress("192.0.2.30")
                  .build());

      passwordEncoder.releaseLogin();

      assertThatThrownBy(() -> login.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(InvalidCredentialsException.class);
      assertCallerWasReplaced(caller.getId(), passwordChange.session().getId(), 2);
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT result::text FROM credential_attempt WHERE account_id = ? AND credential_kind = 'ACCOUNT_LOGIN'",
                  String.class,
                  account.getId()))
          .containsExactly("FAILED");
    } finally {
      passwordEncoder.releaseLogin();
    }
  }

  @Test
  @DisplayName(
      "Should reject an old-password login when password change completes after upgrade check")
  void shouldRejectOldPasswordLoginWhenPasswordChangeCompletesAfterUpgradeCheck() throws Exception {
    var oldPassword = UUID.randomUUID().toString();
    var newPassword = UUID.randomUUID().toString();
    account =
        authTestSupport.createAccount(
            builder -> builder.passwordHash(passwordEncoder.encode(oldPassword)));
    var caller = refreshTokenService.createSession(account, "password-change-device").session();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var login =
          executor.submit(() -> {
            passwordEncoder.pauseAfterNextUpgradeCheck();
            return loginService.login(
                LoginCommand.builder()
                    .email(account.getEmail())
                    .password(oldPassword)
                    .deviceName("racing-login-device")
                    .ipAddress("127.0.0.1")
                    .build());
          });

      passwordEncoder.awaitLoginUpgradeChecked();

      var passwordChange =
          passwordChangeService.changePassword(
              identity(caller.getId()),
              ChangePasswordCommand.builder()
                  .currentPassword(oldPassword)
                  .newPassword(newPassword)
                  .ipAddress("192.0.2.30")
                  .build());

      passwordEncoder.releaseLogin();

      assertThatThrownBy(() -> login.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(InvalidCredentialsException.class);
      assertCallerWasReplaced(caller.getId(), passwordChange.session().getId(), 2);
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT result::text FROM credential_attempt WHERE account_id = ? AND credential_kind = 'ACCOUNT_LOGIN'",
                  String.class,
                  account.getId()))
          .containsExactly("FAILED");
    } finally {
      passwordEncoder.releaseLogin();
    }
  }

  @Test
  @DisplayName("Should revoke old-password login when login commits before waiting password change")
  void shouldRevokeOldPasswordLoginWhenLoginCommitsBeforeWaitingPasswordChange() throws Exception {
    var oldPassword = UUID.randomUUID().toString();
    var newPassword = UUID.randomUUID().toString();
    account =
        authTestSupport.createAccount(
            builder -> builder.passwordHash(passwordEncoder.encode(oldPassword)));
    var caller = refreshTokenService.createSession(account, "password-change-device").session();
    var tableLocked = new CountDownLatch(1);
    var releaseTable = new CountDownLatch(1);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var blocker = executor.submit(() -> holdAuthSessionTableLock(tableLocked, releaseTable));
      assertThat(tableLocked.await(10, TimeUnit.SECONDS))
          .as("auth-session table should be locked before the racing login")
          .isTrue();

      var login =
          executor.submit(() ->
              loginService.login(
                  LoginCommand.builder()
                      .email(account.getEmail())
                      .password(oldPassword)
                      .deviceName("racing-login-device")
                      .ipAddress("127.0.0.1")
                      .build()));
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() ->
              assertThat(hasWaitingAuthSessionInsert())
                  .as("login should hold the account lock while its session insert waits")
                  .isTrue());

      var passwordChange =
          executor.submit(() ->
              passwordChangeService.changePassword(
                  identity(caller.getId()),
                  ChangePasswordCommand.builder()
                      .currentPassword(oldPassword)
                      .newPassword(newPassword)
                      .ipAddress("192.0.2.30")
                      .build()));
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() ->
              assertThat(hasPasswordChangeWaitingForAccountLock())
                  .as("password change should wait for the login's account lock")
                  .isTrue());

      releaseTable.countDown();
      var loginResult = login.get(10, TimeUnit.SECONDS);
      var passwordChangeResult = passwordChange.get(10, TimeUnit.SECONDS);
      blocker.get(10, TimeUnit.SECONDS);

      var racedSession =
          authSessionRepository.findById(loginResult.session().getId()).orElseThrow();
      assertThat(racedSession.getRevokedAt()).isNotNull();
      assertThat(racedSession.getRevokedReason())
          .isEqualTo(SessionRevocationReason.PASSWORD_CHANGE);
      assertCallerWasReplaced(caller.getId(), passwordChangeResult.session().getId(), 3);
    } finally {
      releaseTable.countDown();
    }
  }

  private void assertCallerWasReplaced(
      UUID callerSessionId, UUID replacementSessionId, int expectedSessionCount) {
    var sessions = authSessionRepository.findByAccountId(account.getId());
    assertThat(sessions).hasSize(expectedSessionCount);
    assertThat(sessions)
        .filteredOn(session -> session.getId().equals(callerSessionId))
        .singleElement()
        .satisfies(caller -> {
          assertThat(caller.getRevokedAt()).isNotNull();
          assertThat(caller.getRevokedReason()).isEqualTo(SessionRevocationReason.PASSWORD_CHANGE);
        });
    assertThat(sessions)
        .filteredOn(session -> session.getRevokedAt() == null)
        .singleElement()
        .satisfies(replacement -> {
          assertThat(replacement.getId()).isEqualTo(replacementSessionId);
          assertThat(replacement.getId()).isNotEqualTo(callerSessionId);
        });
  }

  @Test
  @DisplayName("Should rotate the saved code once when two recoveries finish hashing together")
  void shouldRotateSavedCodeOnceWhenTwoRecoveriesFinishHashingTogether() throws Exception {
    account = authTestSupport.createAccount();
    var session = refreshTokenService.createSession(account, "browser").session();
    var code = issueCode(identity(session.getId()));
    var command = redemption(code);
    passwordEncoder.pauseNextEncodes(2);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var first = executor.submit(() -> recoverOnce(command));
      var second = executor.submit(() -> recoverOnce(command));
      try {
        passwordEncoder.awaitPasswordHashes();
      } finally {
        passwordEncoder.releasePasswordChanges();
      }

      var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertThat(results.stream().filter(Optional::isPresent).count()).isOne();
      var winner = results.stream().flatMap(Optional::stream).findFirst().orElseThrow();
      var next =
          RedeemPasswordResetCommand.builder()
              .code(winner.recoveryCode())
              .newPassword("second replacement")
              .ipAddress(recoverySource.address())
              .build();
      assertThat(passwordReset.recover(next).loginProof()).isNotEmpty();
    }
  }

  @Test
  @DisplayName("Should roll back offline recovery when journal completion times out")
  void shouldRollBackOfflineRecoveryWhenJournalCompletionTimesOut() throws Exception {
    var caller = authTestSupport.createIdentity();
    account = caller.account();
    var command = redemption(issueCode(authTestSupport.identityOf(caller)));

    blockRecoveryCompletion(command);

    var unchanged = userAccountRepository.findById(account.getId()).orElseThrow();
    assertThat(passwordEncoder.matches(authTestSupport.password(), unchanged.getPasswordHash()))
        .isTrue();
    assertThat(unchanged.getPasswordRevision()).isEqualTo(account.getPasswordRevision());
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT num_nonnulls(login_proof_digest, login_proof_revision, login_proof_expires_at)
                FROM user_account WHERE id = ?
                """,
                Integer.class,
                account.getId()))
        .isZero();
    assertThat(
            authSessionRepository.findById(caller.session().getId()).orElseThrow().getRevokedAt())
        .isNull();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT operation FROM security_audit_event WHERE actor_account_id = ?",
                String.class,
                account.getId()))
        .containsExactly("issueRecoveryCode");
    assertThat(
            jdbcTemplate.queryForList(
                """
                SELECT result::text FROM credential_attempt
                WHERE credential_kind = 'RECOVERY_CODE' AND ip_address = ?::inet
                """,
                String.class,
                recoverySource.address()))
        .singleElement()
        .isNull();
    assertThat(passwordReset.recover(command).loginProof()).isNotBlank();
  }

  private void blockRecoveryCompletion(RedeemPasswordResetCommand command) throws Exception {
    passwordEncoder.pauseNextEncodes(1);
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var recovery = executor.submit(() -> passwordReset.recover(command));
      try {
        passwordEncoder.awaitPasswordHashes();
        var reservation =
            jdbcTemplate.queryForObject(
                """
                SELECT id FROM credential_attempt
                WHERE credential_kind = 'RECOVERY_CODE' AND ip_address = ?::inet AND result IS NULL
                """,
                UUID.class,
                recoverySource.address());
        var target =
            RowLockTarget.builder()
                .dataSource(dataSource)
                .table("credential_attempt")
                .rowId(reservation)
                .build();
        try (var _ = lockRow(target)) {
          passwordEncoder.releasePasswordChanges();
          assertThatThrownBy(() -> recovery.get(15, TimeUnit.SECONDS))
              .isInstanceOf(ExecutionException.class)
              .hasCauseInstanceOf(CredentialAttemptUnavailableException.class)
              .rootCause()
              .hasMessageContainingAll("lock timeout", "credential_attempt");
        }
      } finally {
        passwordEncoder.releasePasswordChanges();
      }
    }
  }

  private Optional<PasswordResetService.RecoveryResult> recoverOnce(
      RedeemPasswordResetCommand command) {
    try {
      return Optional.of(passwordReset.recover(command));
    } catch (InvalidOneTimeCodeException _) {
      return Optional.empty();
    }
  }

  private PasswordChangeResult changePassword(
      UUID callerSessionId, String oldPassword, String newPassword) {
    return passwordChangeService.changePassword(
        identity(callerSessionId),
        ChangePasswordCommand.builder()
            .currentPassword(oldPassword)
            .newPassword(newPassword)
            .ipAddress("192.0.2.30")
            .build());
  }

  private AuthenticatedIdentity identity(UUID sessionId) {
    return AuthenticatedIdentityFixture.accountScopedBuilder()
        .accountId(account.getId())
        .authSessionId(sessionId)
        .householdId(account.getHouseholdId())
        .contextHouseholdId(account.getHouseholdId())
        .build();
  }

  private void collect(
      Future<PasswordChangeResult> attempt,
      List<PasswordChangeResult> successes,
      List<Throwable> failures)
      throws Exception {
    try {
      successes.add(attempt.get(10, TimeUnit.SECONDS));
    } catch (ExecutionException exception) {
      failures.add(exception.getCause());
    }
  }

  private void holdAuthSessionTableLock(CountDownLatch tableLocked, CountDownLatch releaseTable) {
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      // SHARE parks the login's insert and still lets the password change read its session.
      statement.execute("LOCK TABLE auth_session IN SHARE MODE");
      tableLocked.countDown();
      if (!releaseTable.await(10, TimeUnit.SECONDS)) {
        throw new AssertionError("racing login did not release the auth-session table lock");
      }

      connection.rollback();
    } catch (Exception exception) {
      throw new AssertionError("could not coordinate the auth-session table lock", exception);
    }
  }

  private boolean hasWaitingAuthSessionInsert() {
    return queryBoolean(
        """
        SELECT EXISTS (
          SELECT 1
          FROM pg_locks AS lock
          JOIN pg_class AS relation ON relation.oid = lock.relation
          WHERE relation.relname = 'auth_session'
            AND lock.mode = 'RowExclusiveLock'
            AND NOT lock.granted
            AND lock.pid <> pg_backend_pid()
        )
        """);
  }

  private boolean hasPasswordChangeWaitingForAccountLock() {
    return queryBoolean(
        """
        SELECT EXISTS (
          SELECT 1
          FROM pg_stat_activity
          WHERE pid <> pg_backend_pid()
            AND wait_event_type = 'Lock'
            AND wait_event = 'transactionid'
            AND query ILIKE '%user_account%'
            AND query ILIKE '%for update%'
        )
        """);
  }

  private boolean queryBoolean(String sql) {
    try (var connection = dataSource.getConnection();
        var statement = connection.prepareStatement(sql);
        var result = statement.executeQuery()) {
      result.next();
      return result.getBoolean(1);
    } catch (Exception exception) {
      throw new AssertionError("could not inspect PostgreSQL lock state", exception);
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class PasswordEncoderTestConfig {

    @Bean
    @Primary
    PausingPasswordEncoder pausingPasswordEncoder(
        @Qualifier("passwordEncoder") PasswordEncoder delegate, DataSource dataSource) {
      return new PausingPasswordEncoder(delegate, dataSource);
    }
  }

  static final class PausingPasswordEncoder implements PasswordEncoder {

    private final PasswordEncoder delegate;
    private final DataSource dataSource;
    private final ThreadLocal<PausePoint> pausePoint = new ThreadLocal<>();
    private final AtomicReference<PauseGate> pauseGate = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> pausePrepared =
        new AtomicReference<>(new CountDownLatch(1));
    private final AtomicBoolean observePasswordChange = new AtomicBoolean();
    private final AtomicReference<TransactionObservation> matchObservation =
        new AtomicReference<>();
    private final AtomicReference<TransactionObservation> encodeObservation =
        new AtomicReference<>();
    private final AtomicReference<EncodeGate> encodeGate = new AtomicReference<>();

    private PausingPasswordEncoder(PasswordEncoder delegate, DataSource dataSource) {
      this.delegate = delegate;
      this.dataSource = dataSource;
    }

    void observeNextPasswordChange() {
      observePasswordChange.set(true);
    }

    TransactionObservation matchObservation() {
      return matchObservation.get();
    }

    TransactionObservation encodeObservation() {
      return encodeObservation.get();
    }

    void pauseNextEncodes(int count) {
      encodeGate.set(new EncodeGate(new CountDownLatch(count), new CountDownLatch(1)));
    }

    void awaitPasswordHashes() throws InterruptedException {
      assertThat(currentEncodeGate().encoded().await(10, TimeUnit.SECONDS))
          .as("password hashing should finish before completion starts")
          .isTrue();
    }

    void releasePasswordChanges() {
      var gate = encodeGate.getAndSet(null);
      if (gate != null) {
        gate.continueChanges().countDown();
      }
    }

    void pauseAfterNextSuccessfulMatch() {
      preparePause(PausePoint.SUCCESSFUL_MATCH);
    }

    void pauseAfterNextUpgradeCheck() {
      preparePause(PausePoint.UPGRADE_CHECK);
    }

    void awaitLoginVerified() throws InterruptedException {
      assertThat(pausePrepared.get().await(10, TimeUnit.SECONDS))
          .as("old-password login should prepare the verified interleaving point")
          .isTrue();
      assertThat(currentGate().loginPaused().await(10, TimeUnit.SECONDS))
          .as("old-password login should reach the verified interleaving point")
          .isTrue();
    }

    void awaitLoginUpgradeChecked() throws InterruptedException {
      assertThat(pausePrepared.get().await(10, TimeUnit.SECONDS))
          .as("old-password login should prepare the post-lock interleaving point")
          .isTrue();
      assertThat(currentGate().loginPaused().await(10, TimeUnit.SECONDS))
          .as("old-password login should reach the post-lock interleaving point")
          .isTrue();
    }

    void releaseLogin() {
      var gate = pauseGate.getAndSet(null);
      if (gate != null) {
        gate.continueLogin().countDown();
      }

      pausePrepared.set(new CountDownLatch(1));
    }

    void reset() {
      releaseLogin();
      releasePasswordChanges();
      observePasswordChange.set(false);
      matchObservation.set(null);
      encodeObservation.set(null);
    }

    @Override
    public String encode(CharSequence rawPassword) {
      var encoded = delegate.encode(rawPassword);
      if (observePasswordChange.compareAndSet(true, false)) {
        encodeObservation.set(observeTransaction());
      }

      pauseEncodedPasswordChange();
      return encoded;
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      var matches = delegate.matches(rawPassword, encodedPassword);
      if (observePasswordChange.get()) {
        matchObservation.set(observeTransaction());
      }

      if (matches) {
        pauseIfRequested(PausePoint.SUCCESSFUL_MATCH);
      }

      return matches;
    }

    @Override
    public boolean upgradeEncoding(String encodedPassword) {
      var upgradeEncoding = delegate.upgradeEncoding(encodedPassword);
      pauseIfRequested(PausePoint.UPGRADE_CHECK);
      return upgradeEncoding;
    }

    private void preparePause(PausePoint point) {
      pausePoint.set(point);
      pauseGate.set(new PauseGate(new CountDownLatch(1), new CountDownLatch(1)));
      pausePrepared.get().countDown();
    }

    private PauseGate currentGate() {
      var gate = pauseGate.get();
      if (gate == null) {
        throw new AssertionError("no login pause has been prepared");
      }

      return gate;
    }

    private EncodeGate currentEncodeGate() {
      var gate = encodeGate.get();
      if (gate == null) {
        throw new AssertionError("no password-change encode gate has been prepared");
      }

      return gate;
    }

    private TransactionObservation observeTransaction() {
      return new TransactionObservation(
          TransactionSynchronizationManager.isActualTransactionActive(),
          TransactionSynchronizationManager.hasResource(dataSource));
    }

    private void pauseEncodedPasswordChange() {
      var gate = encodeGate.get();
      if (gate == null) {
        return;
      }

      gate.encoded().countDown();
      try {
        if (!gate.continueChanges().await(10, TimeUnit.SECONDS)) {
          throw new AssertionError("password-change encode gate was never released");
        }
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
        throw new AssertionError("password-change encode gate was interrupted", exception);
      }
    }

    private void pauseIfRequested(PausePoint point) {
      if (pausePoint.get() != point) {
        return;
      }

      pausePoint.remove();
      var gate = currentGate();
      gate.loginPaused().countDown();
      try {
        if (!gate.continueLogin().await(10, TimeUnit.SECONDS)) {
          throw new AssertionError("password change did not release the paused login");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("paused login was interrupted", e);
      }
    }

    private enum PausePoint {
      SUCCESSFUL_MATCH,
      UPGRADE_CHECK
    }

    private record PauseGate(CountDownLatch loginPaused, CountDownLatch continueLogin) {}

    private record EncodeGate(CountDownLatch encoded, CountDownLatch continueChanges) {}
  }

  private record TransactionObservation(boolean transactionActive, boolean connectionBound) {

    private static final TransactionObservation NONE = new TransactionObservation(false, false);
  }

  @Test
  @DisplayName("Should preserve the saved code when a session ends during fresh verification")
  void shouldPreserveSavedCodeWhenSessionEndsDuringFreshVerification() throws Exception {
    assertSavedCodeSurvives(caller -> logout.logout(caller.rawRefreshToken()));
  }

  @Test
  @DisplayName("Should preserve the saved code when the password changes during fresh verification")
  void shouldPreserveSavedCodeWhenPasswordChangesDuringFreshVerification() throws Exception {
    assertSavedCodeSurvives(caller ->
        changePassword(caller.session().getId(), authTestSupport.password(), "different password"));
  }

  private void assertSavedCodeSurvives(Consumer<AuthTestSupport.TestIdentity> duringVerification)
      throws Exception {
    var caller = authTestSupport.createIdentity();
    account = caller.account();
    var identity = authTestSupport.identityOf(caller);
    var command =
        ReauthenticationCommand.builder()
            .password(authTestSupport.password())
            .ipAddress(recoverySource.address())
            .build();
    var original = recoveryCodes.replace(identity, command);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var replacing =
          executor.submit(() -> {
            passwordEncoder.pauseAfterNextSuccessfulMatch();
            return recoveryCodes.replace(identity, command);
          });
      try {
        passwordEncoder.awaitLoginVerified();
        duringVerification.accept(caller);
      } finally {
        passwordEncoder.releaseLogin();
      }

      assertThatThrownBy(() -> replacing.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(AuthenticationRequiredException.class);
    }

    assertThat(passwordReset.recover(redemption(original)).loginProof()).isNotEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse an unused recovery proof when a signed-in password change follows recovery")
  void shouldRefuseUnusedRecoveryProofWhenSignedInPasswordChangeFollowsRecovery() {
    var caller = authTestSupport.createIdentity();
    account = caller.account();
    var code = issueCode(authTestSupport.identityOf(caller));
    var recovery = passwordReset.recover(redemption(code));
    var login =
        LoginCommand.builder().email(account.getEmail()).ipAddress(recoverySource.address());
    var session = loginService.login(login.password("recovered password").build()).session();
    changePassword(session.getId(), "recovered password", "changed password");

    var wrong = login.password("wrong").build();
    for (var i = 0; i < 5; i++) {
      assertThatThrownBy(() -> loginService.login(wrong))
          .isInstanceOf(InvalidCredentialsException.class);
    }

    var withOldProof = login.password("changed password").loginProof(recovery.loginProof()).build();
    assertThatThrownBy(() -> loginService.login(withOldProof))
        .isInstanceOf(TooManyLoginAttemptsException.class);
  }

  @Test
  @DisplayName(
      "Should refuse recovery without auditing success when the Account disappears during hashing")
  void shouldRefuseRecoveryWithoutAuditingSuccessWhenAccountDisappearsDuringHashing()
      throws Exception {
    var caller = authTestSupport.createIdentity();
    account = caller.account();
    var accountId = account.getId();
    var identity = authTestSupport.identityOf(caller);
    var saved = issueCode(identity);

    assertRecoveryRefusedDuringHashing(
        saved,
        () -> {
          authTestSupport.deleteAccount(accountId);
          account = null;
        });

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT operation FROM security_audit_event WHERE actor_account_id = ?",
                String.class,
                accountId))
        .containsExactly("issueRecoveryCode");
  }

  @Test
  @DisplayName("Should preserve the newly issued code when it replaces a code being redeemed")
  void shouldPreserveNewlyIssuedCodeWhenItReplacesCodeBeingRedeemed() throws Exception {
    var caller = authTestSupport.createIdentity();
    account = caller.account();
    var identity = authTestSupport.identityOf(caller);
    var saved = issueCode(identity);
    var replacement = new AtomicReference<String>();

    assertRecoveryRefusedDuringHashing(saved, () -> replacement.set(issueCode(identity)));

    assertThat(passwordReset.recover(redemption(replacement.get())).loginProof()).isNotBlank();
  }

  private String issueCode(AuthenticatedIdentity identity) {
    return recoveryCodes.replace(
        identity,
        ReauthenticationCommand.builder()
            .password(authTestSupport.password())
            .ipAddress(recoverySource.address())
            .build());
  }

  private RedeemPasswordResetCommand redemption(String code) {
    return RedeemPasswordResetCommand.builder()
        .code(code)
        .newPassword("recovered password")
        .ipAddress(recoverySource.address())
        .build();
  }

  private void assertRecoveryRefusedDuringHashing(String code, Runnable concurrentChange)
      throws Exception {
    var request = redemption(code);
    passwordEncoder.pauseNextEncodes(1);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var recovery = executor.submit(() -> passwordReset.recover(request));
      try {
        passwordEncoder.awaitPasswordHashes();
        concurrentChange.run();
      } finally {
        passwordEncoder.releasePasswordChanges();
      }

      assertThatThrownBy(() -> recovery.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(InvalidOneTimeCodeException.class);
    }
  }
}
