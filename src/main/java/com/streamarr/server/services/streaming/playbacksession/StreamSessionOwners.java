package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** The playback session that the events of each stream session reach. */
final class StreamSessionOwners {
  private final ConcurrentHashMap<StreamSessionRegistration, PlaybackSession> owners =
      new ConcurrentHashMap<>();
  // Only a failure report resolves the playback session of a retired stream session.
  private final ConcurrentHashMap<StreamSessionRegistration, PlaybackSession> retiredOwners =
      new ConcurrentHashMap<>();

  void add(StreamSessionRegistration registration, PlaybackSession owner) {
    owners.put(registration, owner);
  }

  /** Removes the stream session only while {@code owner} still owns it. */
  void remove(StreamSessionRegistration registration, PlaybackSession owner) {
    owners.remove(registration, owner);
  }

  Optional<PlaybackSession> ownerOf(StreamSessionRegistration registration) {
    return Optional.ofNullable(owners.get(registration));
  }

  void addRetired(StreamSessionRegistration registration, PlaybackSession owner) {
    retiredOwners.put(registration, owner);
  }

  void removeRetired(StreamSessionRegistration registration, PlaybackSession owner) {
    retiredOwners.remove(registration, owner);
  }

  // A track switch or a recovery adds the retired owner before it removes the current one, so a
  // lookup in this order finds the owner while it moves.
  Optional<PlaybackSession> ownerOfAFailedStreamSession(StreamSessionRegistration registration) {
    return ownerOf(registration).or(() -> Optional.ofNullable(retiredOwners.get(registration)));
  }
}
