package com.streamarr.server.services.authorization;

import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Instant;
import java.util.UUID;

/**
 * The one authorization entry point (ADR 0015, ADR 0025). Resolvers and controllers resolve the
 * identity here on the request thread and pass explicit ids down; services and batch loaders never
 * touch the SecurityContext.
 */
public interface AuthorizationService {

  AuthenticatedIdentity currentIdentity();

  /**
   * The raw value of the signature-verified token that authenticated this request. Sourced from the
   * validated token, never from a request parameter, so callers that echo it (e.g. playlist segment
   * URLs) reflect only server-validated input.
   */
  String currentTokenValue();

  /**
   * Expiry of the verified token that authenticated this request, never reparsed from the raw
   * value, so derived tokens cap their lifetime against trusted input. Never null.
   */
  Instant currentTokenExpiry();

  UUID requireAccountId();

  /** The context Household this session is using; every non-playback token carries one. */
  UUID requireHousehold();

  UUID requireProfile();

  default UUID requireProfile(AuthenticatedIdentity identity) {
    var profileId = identity.profileId();
    if (profileId == null) {
      throw new ProfileRequiredException();
    }

    return profileId;
  }

  default UUID requireViewProfileActivity(AuthenticatedIdentity identity) {
    var profileId = requireProfile(identity);
    requireAllowed(identity, new Intent.ViewProfileActivity(profileId));
    return profileId;
  }

  /**
   * Which titles the selected Profile sees in the Household the session uses (ADR 0015). Reads
   * PostgreSQL on every call, and throws {@link ProfileRequiredException} without a Profile.
   */
  ContentVisibilityPolicy contentVisibility(AuthenticatedIdentity identity);

  /**
   * The same for a view that a manager or ServerAdmin may also open without a selected Profile.
   * Without one no Content Ceiling applies.
   */
  default ContentVisibilityPolicy contentVisibilityIfProfileSelected(
      AuthenticatedIdentity identity) {
    if (identity.profileId() == null) {
      return new Unrestricted();
    }

    return contentVisibility(identity);
  }

  /**
   * Decides a resource operation whose expected denial belongs in the mutation's payload user
   * errors. Callers map {@code Denied} to a typed domain rejection and {@code Failed} to a
   * sanitized {@code AUTHORIZATION_UNAVAILABLE} error.
   */
  Decision<AuthorizationUnit> decide(AuthenticatedIdentity identity, Intent.UnitIntent intent);

  Decision<ProfilePolicyTransition> decide(
      AuthenticatedIdentity identity, Intent.ProfilePolicyChange intent);

  /**
   * Re-evaluates a stored proposal as its originating Account using that Account's current
   * PostgreSQL relationships, without trusting an old token snapshot.
   */
  Decision<AuthorizationUnit> decideForAccount(UUID accountId, Intent.UnitIntent intent);

  /**
   * Gates a whole surface: throws AccessDeniedException (top-level FORBIDDEN) when denied, and
   * {@link com.streamarr.server.exceptions.AuthorizationUnavailableException} when no decision was
   * made.
   */
  AuthorizationUnit requireAllowed(AuthenticatedIdentity identity, Intent.UnitIntent intent);

  /**
   * A pure yes/no for visibility checks that shape an answer (hide versus forbid) rather than gate
   * it: denied is false, and an engine that could not decide fails closed as unavailable.
   */
  default boolean isAllowed(AuthenticatedIdentity identity, Intent.UnitIntent intent) {
    return switch (decide(identity, intent)) {
      case Decision.Allowed<?> _ -> true;
      case Decision.Denied<?> _ -> false;
      case Decision.Failed<?> _ -> throw new AuthorizationUnavailableException();
    };
  }
}
