package com.streamarr.server.services.streaming.playbacksession;

import java.util.UUID;
import lombok.NonNull;

/** The identity of a track switch, which no stream session id replaces. */
record TrackSwitchId(@NonNull UUID value) {

  static TrackSwitchId random() {
    return new TrackSwitchId(UUID.randomUUID());
  }
}
