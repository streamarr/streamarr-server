package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AuthSessionRepositoryCustom {

  /** Whether the session's live Account, Household, and Profile match the playback authority. */
  boolean isLive(PlaybackAuthority authority);

  /** Revokes a live session, returning false when it was missing or already revoked. */
  boolean revoke(UUID sessionId, SessionRevocationReason reason, Instant now);

  /**
   * @return the number of live sessions revoked
   */
  int revokeAllForAccount(UUID accountId, SessionRevocationReason reason, Instant now);

  /**
   * Nulls selected_profile_id on every live session, whoever owns it, that has the Profile selected
   * under that context Household: the Profile stopped being available there (ADR 0024 §Profile
   * sharing).
   */
  int clearProfileSelectionFromLiveSessions(UUID profileId, UUID householdId);

  /**
   * Nulls context_household_id and selected_profile_id on the Account's live sessions whose context
   * is that Household: the visitor's presence there ended. A NULL context resolves to the
   * membership Household at the next token issuance.
   */
  int clearHouseholdContextFromAccountSessions(UUID accountId, UUID householdId);

  /** Revoking a Device registration ends its sessions' refresh authority immediately. */
  int revokeAllForRegistrations(
      List<UUID> registrationIds, SessionRevocationReason reason, Instant now);

  /**
   * Persists only the remembered context Household and selected Profile when the session is still
   * live. Returns false when the session is missing or revoked. The written entity is detached, so
   * neither its revocation fields nor anything else on it is written.
   */
  boolean updateSelectionIfLive(AuthSession session);

  /**
   * Says which of a missed conditional update's two causes applied. Not JpaRepository.existsById,
   * whose auto-flush would answer about the persistence context instead of this connection.
   */
  boolean hasRow(UUID sessionId);

  /**
   * Reads the session under a row-level write lock (SELECT … FOR UPDATE). Refresh acquires it
   * before touching tokens, in the same order revoke() locks, so refresh and revocation serialize
   * on the session row — a successor can never be inserted onto a just-revoked session.
   */
  Optional<AuthSession> lockById(UUID sessionId);

  /** The session's stored selection, read without a lock and past Hibernate's first-level cache. */
  Optional<UUID> findSelectedProfileId(UUID sessionId);

  /** Locks every session of the Account, revoked ones too, in PostgreSQL {@code uuid} order. */
  void lockAllByAccountId(UUID accountId);
}
