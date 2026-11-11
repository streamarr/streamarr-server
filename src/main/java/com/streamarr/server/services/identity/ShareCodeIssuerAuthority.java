package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ShareCode;
import com.streamarr.server.domain.auth.ShareCodeStatus;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.repositories.auth.ShareCodeRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Invalidates live share codes once their issuer, as the Account now stands, may no longer issue
 * one for the Household (ADR 0024 §Share codes). Every change that can take that authority away
 * calls it in its transaction: after the change, or before a deletion, holding the issuer's row.
 */
@Component
@RequiredArgsConstructor
class ShareCodeIssuerAuthority {

  private final ShareCodeRepository shareCodeRepository;
  private final UserAccountRepository userAccountRepository;
  private final AuthorizationService authorizationService;

  /**
   * Invalidates the issuer's live codes for each Household it may no longer issue one for, after a
   * change to its roles, its Household or whether it is enabled; answers how many it invalidated.
   */
  int afterIssuerChanged(UUID issuerAccountId, Instant now) {
    // The change was written past the managed copy, and the decision reads the role from it.
    userAccountRepository.findByIdAndReloadFromDatabase(issuerAccountId);
    return invalidateLiveCodesIssuedBy(
        issuerAccountId, now, shareCode -> !mayStillIssue(issuerAccountId, shareCode));
  }

  /**
   * Invalidates every live code of an issuer just disabled, which may issue none, without asking
   * about each; answers how many.
   */
  int afterIssuerDisabled(UUID issuerAccountId, Instant now) {
    return shareCodeRepository.invalidateLiveIssuedBy(issuerAccountId, now);
  }

  /** Invalidates every live code of an issuer about to be deleted; answers how many. */
  int beforeIssuerDeleted(UUID issuerAccountId, Instant now) {
    // An issue holds the issuer's row while it decides and stores, so once this lock is granted
    // every code it stored has committed and is read below, and a later issue finds no Account.
    userAccountRepository.lockById(issuerAccountId);
    return shareCodeRepository.invalidateLiveIssuedBy(issuerAccountId, now);
  }

  private int invalidateLiveCodesIssuedBy(
      UUID issuerAccountId, Instant now, Predicate<ShareCode> authorityLost) {
    var invalidated = 0;
    for (var shareCode :
        shareCodeRepository.findByIssuerAccountIdAndStatus(issuerAccountId, ShareCodeStatus.LIVE)) {
      if (shareCode.isLiveAt(now)
          && authorityLost.test(shareCode)
          && shareCodeRepository.tryInvalidate(shareCode.getId(), now)) {
        invalidated++;
      }
    }

    return invalidated;
  }

  private boolean mayStillIssue(UUID issuerAccountId, ShareCode shareCode) {
    return switch (authorizationService.decideForAccount(
        issuerAccountId, new Intent.IssueShareCode(shareCode.getHouseholdId()))) {
      case Decision.Allowed<AuthorizationUnit> _ -> true;
      case Decision.Denied<AuthorizationUnit> _ -> false;
      case Decision.Failed<AuthorizationUnit> _ -> throw new AuthorizationUnavailableException();
    };
  }
}
