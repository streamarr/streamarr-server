package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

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

  /**
   * Moves the entries of {@code owner} from what it followed {@code before} to what it follows
   * {@code now}. It adds first, so a lookup finds the owner while a stream session retires.
   */
  void follow(PlaybackSession owner, PlaybackSessionState before, PlaybackSessionState now) {
    if (before == now) {
      return;
    }

    without(now.followedForAFailure(), before.followedForAFailure())
        .forEach(registration -> retiredOwners.put(registration, owner));
    without(now.followed(), before.followed())
        .forEach(registration -> owners.put(registration, owner));
    without(before.followed(), now.followed())
        .forEach(registration -> owners.remove(registration, owner));
    without(before.followedForAFailure(), now.followedForAFailure())
        .forEach(registration -> retiredOwners.remove(registration, owner));
  }

  private static Stream<StreamSessionRegistration> without(
      Set<StreamSessionRegistration> held, Set<StreamSessionRegistration> kept) {
    return held.stream().filter(registration -> !kept.contains(registration));
  }

  /** Removes the stream session only while {@code owner} still owns it. */
  void remove(StreamSessionRegistration registration, PlaybackSession owner) {
    owners.remove(registration, owner);
  }

  Optional<PlaybackSession> ownerOf(StreamSessionRegistration registration) {
    return Optional.ofNullable(owners.get(registration));
  }

  // A retired owner is there before the current one leaves, so a lookup in this order finds it.
  Optional<PlaybackSession> ownerOfAFailedStreamSession(StreamSessionRegistration registration) {
    return ownerOf(registration).or(() -> Optional.ofNullable(retiredOwners.get(registration)));
  }
}
