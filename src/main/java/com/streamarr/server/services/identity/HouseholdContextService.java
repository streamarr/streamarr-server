package com.streamarr.server.services.identity;

import com.streamarr.server.exceptions.DeviceBoundSessionException;
import com.streamarr.server.exceptions.HouseholdAccessDeniedException;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.TokenContext;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Household switching (ADR 0024 §Household), validated live and saved on the session. It always
 * clears the selected Profile, so a mismatched Household and Profile pair can never be minted.
 */
@Service
@RequiredArgsConstructor
public class HouseholdContextService {

  private final LiveSessions liveSessions;
  private final UserAccountRepository userAccountRepository;
  private final SessionContextService sessionContextService;

  @Transactional
  public TokenContext selectHousehold(AuthenticatedIdentity identity, UUID householdId) {
    if (identity.deviceBound()) {
      throw new DeviceBoundSessionException();
    }

    var accountId = identity.accountId();
    var account = liveSessions.loadAccount(accountId);
    var session = liveSessions.lockLiveSession(accountId, identity.authSessionId());

    if (!userAccountRepository.mayUseHousehold(accountId, householdId)) {
      throw new HouseholdAccessDeniedException();
    }

    session.setContextHouseholdId(householdId);
    session.setSelectedProfileId(null);
    sessionContextService.persistSelection(session);

    return TokenContext.of(account, session);
  }
}
