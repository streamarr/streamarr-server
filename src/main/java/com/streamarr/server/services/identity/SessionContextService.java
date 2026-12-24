package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.ProfileAccessDeniedException;
import com.streamarr.server.exceptions.ProfileLockedException;
import com.streamarr.server.exceptions.UnwrittenAuthSessionException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.TokenContext;
import com.streamarr.server.services.authorization.ProfileSafetyRule;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Owns the session's context Household and selected Profile (ADR 0024). Refresh revalidates them
 * against live relationships, never the client's word, and falls back or clears what lapsed.
 */
@Service
@RequiredArgsConstructor
public class SessionContextService {

  private final LiveSessions liveSessions;
  private final UserAccountRepository userAccountRepository;
  private final ProfileRepository profileRepository;
  private final AuthSessionRepository sessionRepository;
  private final ProfileHouseholdShareRepository shareRepository;

  /**
   * Saves an authorized selection. It locks the Profile and its Households before the share, as
   * LINK acceptance does, so a concurrent unshare refuses or clears it, never leaving an ended
   * Profile.
   */
  @Transactional
  public TokenContext saveProfileSelection(AuthenticatedIdentity identity, UUID profileId) {
    var account = liveSessions.loadAccount(identity.accountId());
    if (!profileRepository.lockAllowingReferencesById(profileId)) {
      throw new ProfileAccessDeniedException();
    }

    profileRepository.lockProfileAvailabilityAcrossHouseholds(profileId);
    if (!shareRepository.lockActiveShare(profileId, identity.contextHouseholdId())) {
      throw new ProfileAccessDeniedException();
    }

    var session = liveSessions.lockLiveSession(identity.accountId(), identity.authSessionId());
    if (!identity.contextHouseholdId().equals(session.getContextHouseholdId())) {
      throw new ProfileAccessDeniedException();
    }

    var available = profileRepository.findAvailableInHousehold(identity.contextHouseholdId());
    if (available.stream().noneMatch(profile -> profile.getId().equals(profileId))) {
      throw new ProfileAccessDeniedException();
    }

    if (ProfileSafetyRule.lockedProfiles(available).contains(profileId)) {
      throw new ProfileLockedException();
    }

    session.setSelectedProfileId(profileId);
    persistSelection(session);
    return TokenContext.of(account, session);
  }

  @Transactional
  public TokenContext revalidateStoredContext(UserAccount account, AuthSession session) {
    var contextHouseholdId = session.getContextHouseholdId();
    if (contextHouseholdId == null
        || !userAccountRepository.mayUseHousehold(account.getId(), contextHouseholdId)) {
      return fallBackToMembership(account, session);
    }

    var selectedProfileId = session.getSelectedProfileId();
    if (selectedProfileId != null && !selectable(contextHouseholdId, selectedProfileId)) {
      session.setSelectedProfileId(null);
      persistSelection(session);
    }

    return TokenContext.of(account, session);
  }

  private TokenContext fallBackToMembership(UserAccount account, AuthSession session) {
    session.setContextHouseholdId(account.getHouseholdId());
    session.setSelectedProfileId(null);
    persistSelection(session);
    return TokenContext.of(account, session);
  }

  private boolean selectable(UUID householdId, UUID profileId) {
    var available = profileRepository.findAvailableInHousehold(householdId);
    var stillAvailable = available.stream().anyMatch(profile -> profile.getId().equals(profileId));
    return stillAvailable && !ProfileSafetyRule.lockedProfiles(available).contains(profileId);
  }

  /**
   * Shared by the selection services: writes the remembered context only while the session lives.
   */
  void persistSelection(AuthSession session) {
    if (sessionRepository.updateSelectionIfLive(session)) {
      return;
    }

    throw classifyLostSelection(session.getId());
  }

  // A missing row indicates an unflushed session insert. An existing session that is no longer
  // live requires authentication.
  private RuntimeException classifyLostSelection(UUID sessionId) {
    if (sessionRepository.hasRow(sessionId)) {
      return new AuthenticationRequiredException();
    }

    return new UnwrittenAuthSessionException(sessionId);
  }
}
