package com.streamarr.server.services.streaming.activestream;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.experimental.UtilityClass;

/** Active streams as another server instance's snapshot carries them. */
@UtilityClass
class ActiveStreamStates {

  static ActiveStreamState streamElsewhere(UUID playbackSessionId) {
    return ActiveStreamState.builder()
        .playbackSessionId(playbackSessionId)
        .accountId(UUID.randomUUID())
        .profileId(UUID.randomUUID())
        .authSessionId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .timeline(Optional.empty())
        .decision(Optional.empty())
        .producedRange(Optional.empty())
        .workers(List.of())
        .build();
  }
}
