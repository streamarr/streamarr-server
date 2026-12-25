package com.streamarr.server.services.streaming.playbacksession;

import java.util.UUID;
import lombok.NonNull;

/** The other server instances that hold a playback session, as their snapshots say (ADR 0120). */
public interface OtherHolders {

  /** Whether one holds the playback session, also with a suspended stream session. */
  boolean hold(@NonNull UUID playbackSessionId);

  /** Whether one counts the playback session, so its stream session there is not suspended. */
  boolean count(@NonNull UUID playbackSessionId);
}
