package com.streamarr.server.services.streaming.playbacksession;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The playback session that the events of each stream session reach. */
final class StreamSessionOwners {
  private final ConcurrentHashMap<UUID, PlaybackSession> owners = new ConcurrentHashMap<>();
  // Only a failure report resolves the playback session of a retired stream session.
  private final ConcurrentHashMap<UUID, PlaybackSession> retiredOwners = new ConcurrentHashMap<>();

  void add(UUID streamSessionId, PlaybackSession owner) {
    owners.put(streamSessionId, owner);
  }

  /** Removes the stream session only while {@code owner} still owns it. */
  void remove(UUID streamSessionId, PlaybackSession owner) {
    owners.remove(streamSessionId, owner);
  }

  Optional<PlaybackSession> ownerOf(UUID streamSessionId) {
    return Optional.ofNullable(owners.get(streamSessionId));
  }

  void addRetired(UUID streamSessionId, PlaybackSession owner) {
    retiredOwners.put(streamSessionId, owner);
  }

  void removeRetired(UUID streamSessionId, PlaybackSession owner) {
    retiredOwners.remove(streamSessionId, owner);
  }

  // A track switch or a recovery adds the retired owner before it removes the current one, so a
  // lookup in this order finds the owner while it moves.
  Optional<PlaybackSession> ownerOfAFailedStreamSession(UUID streamSessionId) {
    return ownerOf(streamSessionId)
        .or(() -> Optional.ofNullable(retiredOwners.get(streamSessionId)));
  }
}
