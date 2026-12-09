package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Loads the Account and its live session under lock for a context change. */
@Component
@RequiredArgsConstructor
class LiveSessions {

  private final UserAccountRepository userAccountRepository;
  private final AuthSessionRepository sessionRepository;

  UserAccount loadAccount(UUID accountId) {
    return userAccountRepository
        .findById(accountId)
        .orElseThrow(AuthenticationRequiredException::new);
  }

  /**
   * Missing, foreign and revoked sessions all read as unauthenticated, concealing their existence.
   * The row is locked FOR UPDATE, so a concurrent revoke either committed first or applies after.
   */
  AuthSession lockLiveSession(UUID accountId, UUID sessionId) {
    return sessionRepository
        .lockById(sessionId)
        .filter(session -> session.getAccountId().equals(accountId))
        .filter(session -> session.getRevokedAt() == null)
        .orElseThrow(AuthenticationRequiredException::new);
  }
}
