package com.streamarr.server.services.auth;

import static com.streamarr.server.support.PostgresLockTestSupport.lockAccountRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.PasswordResetCode;
import com.streamarr.server.domain.auth.PasswordResetCodeStatus;
import com.streamarr.server.exceptions.InvalidOneTimeCodeException;
import com.streamarr.server.exceptions.ResourceBusyException;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.CredentialAttemptSource;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A redemption that meets a held Account row must give up within the configured lock timeout
 * instead of holding a pool connection for as long as the other transaction runs.
 */
@Tag("IntegrationTest")
@DisplayName("Password Reset Lock Timeout Integration Tests")
// The same properties as CredentialIssuanceLockTimeoutIT, so both classes share one cached context.
@SpringBootTest(properties = "auth.credential-codes.replacement-lock-timeout=500ms")
class PasswordResetLockTimeoutIT extends AbstractIntegrationTest {

  @Autowired private PasswordResetService passwordResetService;
  @Autowired private PasswordResetCodeRepository resetCodeRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private OpaqueOneTimeCodes opaqueCodes;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private RecoveryCodeService recoveryCodes;

  private final CredentialAttemptSource source = new CredentialAttemptSource();

  @Test
  @DisplayName("Should keep the last check available when recovery cannot lock the Account")
  void shouldKeepLastCheckAvailableWhenRecoveryCannotLockAccount() throws Exception {
    var identity = authTestSupport.createIdentity();
    try {
      var code = issueCode(identity);
      var wrong = redemption(code + "x");
      for (int attempt = 0; attempt < 4; attempt++) {
        assertThatThrownBy(() -> passwordResetService.recover(wrong))
            .isInstanceOf(InvalidOneTimeCodeException.class);
      }

      var request = redemption(code);
      Throwable contention;
      try (var holder = dataSource.getConnection()) {
        holder.setAutoCommit(false);
        lockAccountRow(holder, identity.account().getId());
        contention = catchThrowable(() -> passwordResetService.recover(request));
      }

      assertThat(passwordResetService.recover(request).recoveryCode()).isNotBlank();
      assertThat(contention).isInstanceOf(ResourceBusyException.class);
      assertThat(
              jdbc.queryForList(
                  """
                  SELECT result::text FROM credential_attempt
                  WHERE credential_kind = 'RECOVERY_CODE' AND ip_address = ?::inet
                  """,
                  String.class,
                  source.address()))
          .containsExactlyInAnyOrder(
              "FAILED", "FAILED", "FAILED", "FAILED", "CANCELLED", "SUCCEEDED");
    } finally {
      source.deleteAttempts(jdbc);
      authTestSupport.deleteIdentity(identity);
    }
  }

  private String issueCode(AuthTestSupport.TestIdentity identity) {
    return recoveryCodes.replace(
        authTestSupport.identityOf(identity),
        ReauthenticationCommand.builder()
            .password(authTestSupport.password())
            .ipAddress(source.address())
            .build());
  }

  private RedeemPasswordResetCommand redemption(String code) {
    return RedeemPasswordResetCommand.builder()
        .code(code)
        .newPassword(UUID.randomUUID().toString())
        .ipAddress(source.address())
        .build();
  }

  @Test
  @DisplayName("Should give up redemption within the lock timeout when the Account row is held")
  void shouldGiveUpRedemptionWithinLockTimeoutWhenAccountRowIsHeld() throws Exception {
    var account = authTestSupport.createAccount();
    var passwordHashBefore = account.getPasswordHash();
    var issued = opaqueCodes.issue();
    var code =
        resetCodeRepository.saveAndFlush(
            PasswordResetCode.builder()
                .accountId(account.getId())
                .issuerAccountId(account.getId())
                .expiresAt(Instant.now().plus(Duration.ofHours(1)))
                .publicId(issued.publicId())
                .secretDigest(issued.digest())
                .build());

    try (var executor = Executors.newVirtualThreadPerTaskExecutor();
        var holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      lockAccountRow(holder, account.getId());

      var redemption =
          executor.submit(() -> {
            passwordResetService.redeem(
                RedeemPasswordResetCommand.builder()
                    .code(issued.code())
                    .newPassword("a new passphrase")
                    .ipAddress("192.0.2.30")
                    .build());
            return null;
          });
      // Longer than the configured 500 ms lock timeout and shorter than the 5 s default. The
      // message names the canceled statement and the relation of the row PostgreSQL waited for.
      assertThatThrownBy(() -> redemption.get(3, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(PessimisticLockingFailureException.class)
          .hasMessageContainingAll(
              "for update",
              "canceling statement due to lock timeout",
              "in relation \"user_account\"");
      assertThat(passwordHashOf(account.getId())).isEqualTo(passwordHashBefore);
      assertThat(resetCodeRepository.findById(code.getId()).orElseThrow().getStatus())
          .isEqualTo(PasswordResetCodeStatus.PENDING);
    } finally {
      resetCodeRepository.deleteById(code.getId());
      authTestSupport.deleteAccount(account.getId());
    }
  }

  private String passwordHashOf(UUID accountId) {
    return userAccountRepository.findById(accountId).orElseThrow().getPasswordHash();
  }
}
