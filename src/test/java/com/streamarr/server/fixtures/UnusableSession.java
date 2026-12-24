package com.streamarr.server.fixtures;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import java.time.Instant;
import java.util.UUID;

/** A session that gives its holder no right to check or change the Account's password. */
public enum UnusableSession {
  MISSING {
    @Override
    public UUID saveFor(UUID accountId, AuthSessionRepository sessions) {
      return UUID.randomUUID();
    }
  },
  ANOTHER_ACCOUNTS {
    @Override
    public UUID saveFor(UUID accountId, AuthSessionRepository sessions) {
      return save(AuthSession.builder().accountId(UUID.randomUUID()).build(), sessions);
    }
  },
  REVOKED {
    @Override
    public UUID saveFor(UUID accountId, AuthSessionRepository sessions) {
      return save(
          AuthSession.builder()
              .accountId(accountId)
              .revokedAt(Instant.EPOCH)
              .revokedReason(SessionRevocationReason.LOGOUT)
              .build(),
          sessions);
    }
  },
  BOUND_TO_A_DEVICE {
    @Override
    public UUID saveFor(UUID accountId, AuthSessionRepository sessions) {
      return save(
          AuthSession.builder().accountId(accountId).registrationId(UUID.randomUUID()).build(),
          sessions);
    }
  };

  /** Saves the session where one exists and returns the ID that a token would carry. */
  public abstract UUID saveFor(UUID accountId, AuthSessionRepository sessions);

  private static UUID save(AuthSession session, AuthSessionRepository sessions) {
    return sessions.save(session).getId();
  }
}
