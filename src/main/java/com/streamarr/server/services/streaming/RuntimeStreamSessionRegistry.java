package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The stream sessions of this server instance, one start of each at a time (ADR 0129). A method
 * that takes a registration finds and changes nothing once that start has ended, also after the
 * stream session started again.
 */
public interface RuntimeStreamSessionRegistry {

  /**
   * Registers a start unless a stream session with the same identifier is registered, and answers
   * whether it did. The check and the registration are one step.
   */
  boolean register(StreamSession session);

  /** Saves a stream session unless another start of it is registered. */
  void save(StreamSession session);

  /**
   * Looks a stream session up and, when it admits the request, moves its last access forward. Both
   * are one step with every removal, so a request that finds the stream session counts for it.
   */
  StreamSessionAccess access(
      UUID sessionId, Predicate<StreamSession> admitsRequest, Instant accessedAt);

  /**
   * Moves a still-registered start's last access forward; an earlier time changes nothing. A
   * read-then-{@link #save} would re-insert a session a concurrent destroy removed in between; this
   * cannot, because it never adds a key.
   */
  void touch(StreamSessionRegistration registration, Instant accessedAt);

  /**
   * Records a player's timeline report, which also counts as an access, on a still-registered
   * start. Like {@link #touch}, it never adds a key, and it is one step with conditional removal.
   */
  void updatePlaybackState(
      StreamSessionRegistration registration, int positionSeconds, PlaybackState state);

  Optional<StreamSession> findById(UUID sessionId);

  Optional<StreamSession> find(StreamSessionRegistration registration);

  Optional<StreamSession> remove(StreamSessionRegistration registration);

  /**
   * Removes and returns a start whose last access is before the cutoff. The check and the removal
   * are one step with {@link #access} and {@link #touch}, so a start a request reached first stays.
   */
  Optional<StreamSession> removeIfLastAccessedBefore(
      StreamSessionRegistration registration, Instant cutoff);

  Collection<StreamSession> findAll();

  int count();
}
