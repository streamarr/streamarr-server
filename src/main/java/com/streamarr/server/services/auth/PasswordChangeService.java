package com.streamarr.server.services.auth;

import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.DeviceBoundSessionException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Verifies and hashes outside a transaction, which slow Argon2 would otherwise pin to a pooled
 * connection; only the completion transacts (ADR 0016).
 */
@Service
@RequiredArgsConstructor
public class PasswordChangeService {

  private final UserAccountRepository userAccountRepository;
  private final AuthSessionRepository sessionRepository;
  private final PasswordChangeCompletionService completionService;
  private final AccountPasswordVerifier passwordVerifier;
  private final PasswordEncoder passwordEncoder;

  public PasswordChangeResult changePassword(
      AuthenticatedIdentity identity, ChangePasswordCommand command) {
    if (identity.deviceBound()) {
      throw new DeviceBoundSessionException();
    }

    sessionRepository
        .findById(identity.authSessionId())
        .filter(session -> session.mayManagePasswordOf(identity.accountId()))
        .orElseThrow(AuthenticationRequiredException::new);
    var account =
        userAccountRepository
            .findById(identity.accountId())
            .orElseThrow(AuthenticationRequiredException::new);
    passwordVerifier.verify(account, command.currentPassword(), command.ipAddress());
    var newPasswordHash =
        Optional.ofNullable(passwordEncoder.encode(command.newPassword()))
            .orElseThrow(() -> new IllegalStateException("The password encoder returned no hash"));

    return completionService.complete(
        PasswordChangeCompletionCommand.builder()
            .accountId(account.getId())
            .sessionId(identity.authSessionId())
            .expectedPasswordHash(account.getPasswordHash())
            .newPasswordHash(newPasswordHash)
            .build());
  }
}
