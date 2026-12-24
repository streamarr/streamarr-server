package com.streamarr.server.services.auth;

import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.DeviceBoundSessionException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class RecoveryCodeService {
  private final UserAccountRepository accounts;
  private final AuthSessionRepository sessions;
  private final AccountPasswordVerifier verifier;
  private final RecoveryCodeIssuer issuer;
  private final TransactionTemplate transactions;

  public String replace(AuthenticatedIdentity identity, ReauthenticationCommand command) {
    if (identity.deviceBound()) {
      throw new DeviceBoundSessionException();
    }

    sessions
        .findById(identity.authSessionId())
        .filter(session -> session.mayManagePasswordOf(identity.accountId()))
        .orElseThrow(AuthenticationRequiredException::new);
    var account =
        accounts.findById(identity.accountId()).orElseThrow(AuthenticationRequiredException::new);
    var expectedHash = account.getPasswordHash();
    verifier.verify(account, command.password(), command.ipAddress());
    return transactions.execute(_ -> {
      if (!accounts.lockIfCredentialsUnchanged(identity.accountId(), expectedHash)) {
        throw new AuthenticationRequiredException();
      }

      sessions
          .lockById(identity.authSessionId())
          .filter(session -> session.mayManagePasswordOf(identity.accountId()))
          .orElseThrow(AuthenticationRequiredException::new);
      return issuer.issue(identity.accountId(), "issueRecoveryCode");
    });
  }
}
