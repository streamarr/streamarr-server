package com.streamarr.server.services.streaming.activestream;

import com.streamarr.server.exceptions.ServerInstanceUnreachableException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** What a ServerAdmin does to another viewer's active stream (#752). */
@Service
@RequiredArgsConstructor
public class ActiveStreamAdministrationService {

  private final AuthorizationService authorizationService;
  private final PlaybackSessionService playbackSessions;
  private final ActiveStreamSnapshots snapshots;
  private final ObjectProvider<PlaybackSessionEndBridge> bridges;

  /**
   * Ends what the playback session plays and tells its viewer why. Nothing changes when it already
   * ended or never existed. Throws {@link ServerInstanceUnreachableException} when it may play on
   * another server instance that NATS does not reach. Requires a ServerAdmin, not device-bound.
   */
  public void administrativelyEndPlaybackSession(
      @NonNull AuthenticatedIdentity identity, @NonNull UUID playbackSessionId) {
    authorizationService.requireAllowed(identity, new Intent.AdministrativelyEndPlaybackSession());
    // A playback session that moved can play here and still encode where it came from (ADR 0119).
    var told = areTheOthersTold(playbackSessionId);
    playbackSessions.administrativelyEnd(playbackSessionId);
    if (!told && mayPlayElsewhere(playbackSessionId)) {
      throw new ServerInstanceUnreachableException();
    }
  }

  // The snapshots of the others expire during an outage, so a missing one proves nothing. A
  // playback session that ended here stays held here.
  private boolean mayPlayElsewhere(UUID playbackSessionId) {
    return !playbackSessions.holds(playbackSessionId)
        || snapshots.activeStream(playbackSessionId).isPresent();
  }

  // Without NATS, there is no other server instance.
  private boolean areTheOthersTold(UUID playbackSessionId) {
    var bridge = bridges.getIfAvailable();
    return bridge == null || bridge.tellTheOthers(playbackSessionId);
  }
}
