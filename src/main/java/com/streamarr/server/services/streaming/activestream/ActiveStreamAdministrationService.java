package com.streamarr.server.services.streaming.activestream;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** What a ServerAdmin does to another viewer's active stream (#752). */
@Service
@RequiredArgsConstructor
public class ActiveStreamAdministrationService {

  private final AuthorizationService authorizationService;
  private final PlaybackSessionService playbackSessions;

  /**
   * Ends what the playback session plays and tells its viewer why. Nothing changes when it already
   * ended or never existed. Requires a ServerAdmin on a session that is not device-bound.
   */
  public void administrativelyEndPlaybackSession(
      @NonNull AuthenticatedIdentity identity, @NonNull UUID playbackSessionId) {
    authorizationService.requireAllowed(identity, new Intent.AdministrativelyEndPlaybackSession());
    playbackSessions.administrativelyEnd(playbackSessionId);
  }
}
