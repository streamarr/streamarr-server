package com.streamarr.server.services.identity;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.streaming.PlaybackAuthorityDecision;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * ADR 0018's live playback gate, decided by Cedar (ADR 0025) at stream creation and on every
 * playlist and segment request. A decision that could not be made is unavailable, never a denial.
 */
@Service
@RequiredArgsConstructor
public class PlaybackAuthorizationService implements PlaybackAuthorityGate {

  private final AuthorizationService authorizationService;

  @Override
  public PlaybackAuthorityDecision decide(
      AuthenticatedIdentity identity, PlaybackAuthority authority) {
    if (identity.profileId() == null || !identity.playbackAuthority().equals(authority)) {
      return PlaybackAuthorityDecision.DENIED;
    }

    return switch (authorizationService.decide(identity, new Intent.Playback())) {
      case Decision.Allowed<?> _ -> PlaybackAuthorityDecision.ALLOWED;
      case Decision.Denied<?> _ -> PlaybackAuthorityDecision.DENIED;
      case Decision.Failed<?> _ -> PlaybackAuthorityDecision.UNAVAILABLE;
    };
  }
}
