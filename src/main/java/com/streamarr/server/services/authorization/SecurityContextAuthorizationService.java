package com.streamarr.server.services.authorization;

import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.HideEverything;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.repositories.auth.ContentVisibilityFactsRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.StreamarrAuthenticationToken;
import com.streamarr.server.services.auth.TokenScope;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class SecurityContextAuthorizationService implements AuthorizationService {

  private final AuthorizationDecider decider;
  private final UserAccountRepository userAccountRepository;
  private final ContentVisibilityFactsRepository contentVisibilityFactsRepository;

  @Override
  public AuthenticatedIdentity currentIdentity() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication instanceof StreamarrAuthenticationToken token) {
      return token.getPrincipal();
    }

    throw new AuthenticationRequiredException();
  }

  @Override
  public String currentTokenValue() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication instanceof StreamarrAuthenticationToken token
        && token.getCredentials() instanceof Jwt jwt) {
      return jwt.getTokenValue();
    }

    throw new AuthenticationRequiredException();
  }

  @Override
  public Instant currentTokenExpiry() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication instanceof StreamarrAuthenticationToken token
        && token.getCredentials() instanceof Jwt jwt
        && jwt.getExpiresAt() != null) {
      return jwt.getExpiresAt();
    }

    throw new AuthenticationRequiredException();
  }

  @Override
  public UUID requireAccountId() {
    return currentIdentity().accountId();
  }

  @Override
  public UUID requireHousehold() {
    return currentIdentity().contextHouseholdId();
  }

  @Override
  public UUID requireProfile() {
    return requireProfile(currentIdentity());
  }

  @Override
  public ContentVisibilityPolicy contentVisibility(AuthenticatedIdentity identity) {
    var profileId = requireProfile(identity);
    try {
      return contentVisibilityFactsRepository
          .findByProfileIdAndHouseholdId(profileId, identity.contextHouseholdId())
          .map(ContentVisibilityRule::policyOf)
          .orElseGet(HideEverything::new);
    } catch (DataAccessException failure) {
      log.error("The content policy of Profile {} could not be read", profileId, failure);
      throw new AuthorizationUnavailableException();
    }
  }

  @Override
  public Decision<AuthorizationUnit> decide(
      AuthenticatedIdentity identity, Intent.UnitIntent intent) {
    return decider.decide(identity, intent);
  }

  @Override
  public Decision<ProfilePolicyTransition> decide(
      AuthenticatedIdentity identity, Intent.ProfilePolicyChange intent) {
    return decider.decide(identity, intent);
  }

  @Override
  public Decision<AuthorizationUnit> decideForAccount(UUID accountId, Intent.UnitIntent intent) {
    return userAccountRepository
        .findById(accountId)
        .<Decision<AuthorizationUnit>>map(
            account -> decider.decide(storedIdentity(account), intent))
        .orElseGet(() -> new Decision.Denied<>(Decision.DenialReason.POLICY));
  }

  @Override
  public AuthorizationUnit requireAllowed(
      AuthenticatedIdentity identity, Intent.UnitIntent intent) {
    return switch (decide(identity, intent)) {
      case Decision.Allowed<AuthorizationUnit>(var value) -> value;
      case Decision.Denied<AuthorizationUnit> _ -> throw new AccessDeniedException("Not allowed.");
      case Decision.Failed<AuthorizationUnit> _ -> throw new AuthorizationUnavailableException();
    };
  }

  private static AuthenticatedIdentity storedIdentity(UserAccount account) {
    return AuthenticatedIdentity.builder()
        .accountId(account.getId())
        .authSessionId(new UUID(0, 0))
        .scope(TokenScope.ACCOUNT)
        .householdId(account.getHouseholdId())
        .householdRole(account.getHouseholdRole())
        .contextHouseholdId(account.getHouseholdId())
        .build();
  }
}
