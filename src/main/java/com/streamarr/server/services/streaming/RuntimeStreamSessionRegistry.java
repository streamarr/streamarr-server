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
   * whether it did, in one step. Nothing else adds a stream session. A look-up answers the
   * registered object itself, so a change to it needs no further call.
   */
  boolean register(StreamSession session);

  /**
   * Puts a stream session in the place of the registered one of the same start, unless that start
   * has ended, in one step with every removal. Only for a start that has not answered yet, because
   * a change to the former object is lost.
   */
  void replace(StreamSession session);

  /**
   * Looks a stream session up and, when it admits the request, moves its last access forward. Both
   * are one step with every removal, so a request that finds the stream session counts for it.
   */
  StreamSessionAccess access(
      UUID sessionId, Predicate<StreamSession> admitsRequest, Instant accessedAt);

  /**
   * Moves a still-registered start's last access forward; an earlier time changes nothing. The
   * look-up and the change are one step with every removal.
   */
  void touch(StreamSessionRegistration registration, Instant accessedAt);

  /**
   * Records a player's timeline report, which also counts as an access, on a still-registered
   * start. Like {@link #touch}, it is one step with every removal.
   */
  void updatePlaybackState(
      StreamSessionRegistration registration, int positionSeconds, PlaybackState state);

  Optional<StreamSession> findById(UUID sessionId);

  Optional<StreamSession> find(StreamSessionRegistration registration);

  /** Whether the start has not ended. */
  default boolean isRegistered(StreamSessionRegistration registration) {
    return find(registration).isPresent();
  }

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
