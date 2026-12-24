package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.domain.auth.PasswordResetCode;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.exceptions.InvalidOneTimeCodeException;
import com.streamarr.server.properties.CredentialCodeProperties;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import java.time.Clock;
import java.util.Set;
import lombok.RequiredArgsConstructor;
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
  private final SecurityAuditEventRepository audit;
  private final CredentialAttemptGate credentialAttempts;
  private final PasswordEncoder passwordEncoder;
  private final KnownClientTokenService knownClientTokens;
  private final TransactionTemplate transactionTemplate;
  private final CredentialCodeProperties properties;
  private final Clock clock;

  public KnownClientToken redeem(RedeemPasswordResetCommand command) {
    var code = resolvePending(command.code(), command.ipAddress());
    var newPasswordHash = passwordEncoder.encode(command.newPassword());

    var passwordRevision =
        transactionTemplate.execute(_ -> {
          var locked =
              userAccountRepository.lockByIds(
                  Set.of(code.getAccountId()), properties.replacementLockTimeout());
          if (!locked.contains(code.getAccountId())) {
            // The code row is deleted with its Account, so the code itself is gone too.
            throw new InvalidOneTimeCodeException();
          }

          var now = clock.instant();
          if (!resetCodeRepository.markRedeemedIfPendingAndUnexpired(code.getId(), now)) {
            throw new InvalidOneTimeCodeException();
          }

          var revision =
              userAccountRepository.replacePassword(code.getAccountId(), newPasswordHash);
          authSessionRepository.revokeAllForAccount(
              code.getAccountId(), SessionRevocationReason.PASSWORD_CHANGE, now);
          audit.append(
              SecurityAuditEntry.builder()
                  .actorAccountId(code.getAccountId())
                  .operation("redeemPasswordReset")
                  .resource("accountId", code.getAccountId())
                  .build());
          return revision;
        });
    return knownClientTokens.issue(code.getAccountId(), passwordRevision);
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
