package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.domain.auth.PasswordResetCode;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.exceptions.CredentialMutationBusyException;
import com.streamarr.server.exceptions.InvalidOneTimeCodeException;
import com.streamarr.server.properties.CredentialCodeProperties;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Redeems password-reset codes, disabled Accounts included (ADR 0024 §Account): it changes the
 * password and revokes refresh sessions, but neither enables the Account nor creates a session.
 */
@Service
@RequiredArgsConstructor
public class PasswordResetService {

  private final PasswordResetCodeRepository resetCodeRepository;
  private final UserAccountRepository userAccountRepository;
  private final AuthSessionRepository authSessionRepository;
  private final OpaqueOneTimeCodes opaqueCodes;
  private final RecoveryCodeIssuer recoveryCodes;
  private final SecurityAuditEventRepository audit;
  private final CredentialAttemptGate credentialAttempts;
  private final PasswordEncoder passwordEncoder;
  private final TransactionTemplate transactionTemplate;
  private final CredentialCodeProperties properties;
  private final Clock clock;

  public static final Duration PROOF_LIFETIME = Duration.ofMinutes(5);

  public String redeem(RedeemPasswordResetCommand command) {
    var code = resolvePending(command.code(), command.ipAddress());
    var newPasswordHash = passwordEncoder.encode(command.newPassword());

    return transactionTemplate.execute(_ -> {
      lockAccount(code.getAccountId());
      if (!resetCodeRepository.markRedeemedIfPendingAndUnexpired(code.getId(), clock.instant())) {
        throw new InvalidOneTimeCodeException();
      }

      var proof = replacePassword(code.getAccountId(), newPasswordHash);
      audit.append(
          SecurityAuditEntry.builder()
              .actorAccountId(code.getAccountId())
              .operation("redeemPasswordReset")
              .resource("accountId", code.getAccountId())
              .build());
      return proof;
    });
  }

  public RecoveryResult recover(RedeemPasswordResetCommand command) {
    var presented = opaqueCodes.parse(command.code()).orElseThrow(InvalidOneTimeCodeException::new);
    var code = userAccountRepository.findRecoveryCode(presented.publicId()).orElse(null);
    var metadata =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.RECOVERY_CODE)
            .credentialId(code == null ? null : code.id())
            .ipAddress(command.ipAddress())
            .build();
    return credentialAttempts.attempt(
        metadata,
        () -> {
          if (code == null || !opaqueCodes.matches(presented, code.digest())) {
            throw new InvalidOneTimeCodeException();
          }

          return passwordEncoder.encode(command.newPassword());
        },
        hash -> {
          try {
            lockAccount(code.accountId());
          } catch (CannotAcquireLockException busy) {
            throw new CredentialMutationBusyException(busy);
          }

          // A concurrent redemption or reissue may have replaced the code during Argon2.
          userAccountRepository
              .findRecoveryCode(presented.publicId())
              .filter(current -> current.id().equals(code.id()))
              .orElseThrow(InvalidOneTimeCodeException::new);
          var proof = replacePassword(code.accountId(), hash);
          return new RecoveryResult(
              proof, recoveryCodes.issue(code.accountId(), "recoverPassword"));
        });
  }

  public record RecoveryResult(String loginProof, String recoveryCode) {
    @Override
    public String toString() {
      return "RecoveryResult[REDACTED]";
    }
  }

  private void lockAccount(UUID accountId) {
    var locked =
        userAccountRepository.lockByIds(Set.of(accountId), properties.replacementLockTimeout());
    if (!locked.contains(accountId)) {
      throw new InvalidOneTimeCodeException();
    }
  }

  private String replacePassword(UUID accountId, String hash) {
    if (!userAccountRepository.trySetPasswordHash(accountId, hash)) {
      throw new IllegalStateException(
          "Password write for locked Account %s changed no row".formatted(accountId));
    }

    var proof = opaqueCodes.issue().code();
    credentialAttempts.protectLogin(accountId, proof);
    authSessionRepository.revokeAllForAccount(
        accountId, SessionRevocationReason.PASSWORD_CHANGE, clock.instant());
    return proof;
  }

  private PasswordResetCode resolvePending(String rawCode, String ipAddress) {
    var presented = opaqueCodes.parse(rawCode).orElseThrow(InvalidOneTimeCodeException::new);
    var code = resetCodeRepository.findByPublicId(presented.publicId()).orElse(null);
    return credentialAttempts.attempt(
        codeMetadata(code, ipAddress),
        () -> {
          if (code == null) {
            throw new InvalidOneTimeCodeException();
          }

          if (!opaqueCodes.matches(presented, code.getSecretDigest())) {
            throw new InvalidOneTimeCodeException();
          }

          if (!code.isRedeemableAt(clock.instant())) {
            throw new InvalidOneTimeCodeException();
          }

          return code;
        });
  }

  private static CredentialAttemptMetadata codeMetadata(PasswordResetCode code, String ipAddress) {
    return CredentialAttemptMetadata.builder()
        .kind(CredentialKind.PASSWORD_RESET_CODE)
        .credentialId(code == null ? null : code.getId())
        .ipAddress(ipAddress)
        .build();
  }
}
