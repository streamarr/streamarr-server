package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;

public interface PlaybackAuthorityGate {

  /**
   * The live playback authority decision. {@code UNAVAILABLE} means no decision could be made;
   * callers fail closed and report it as unavailable, never as a denial.
   */
  PlaybackAuthorityDecision decide(AuthenticatedIdentity identity, PlaybackAuthority authority);

  /**
   * The authority, once live playback authority allows it. A denial throws {@link
   * AuthenticationRequiredException}; no decision throws {@link AuthorizationUnavailableException}.
   */
  default PlaybackAuthority requireAllowed(
      AuthenticatedIdentity identity, PlaybackAuthority authority) {
    return switch (decide(identity, authority)) {
      case ALLOWED -> authority;
      case DENIED -> throw new AuthenticationRequiredException();
      case UNAVAILABLE -> throw new AuthorizationUnavailableException();
    };
  }
}
