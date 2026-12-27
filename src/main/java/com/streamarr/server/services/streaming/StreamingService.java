package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface StreamingService {

  Outcome<StreamSession, CreateStreamSessionRejection> createSession(
      CreateStreamSessionCommand command);

  /** The end of a copied default audio track on the replacement's grid, without starting it. */
  default Optional<Duration> copiedAudioEnd(
      CreateStreamSessionCommand command,
      MediaProbe source,
      Optional<StreamInfo> selectedSubtitle) {
    return Optional.empty();
  }

  /**
   * Holds a stream session rebuilt from its signed decisions (ADR 0119), and answers false while
   * its stream session ID is still registered. It waits for no cleanup, and starts no job attempt:
   * a segment request starts its variant at that segment, as after a relocation.
   */
  boolean startAgain(StreamSession session);

  /**
   * Refused when the stream session has another delivery or Profile, or when live playback
   * authority denies it. Throws {@link AuthorizationUnavailableException} when no authority
   * decision could be made.
   */
  StreamSessionAccess accessSession(PlaybackRequest request);

  /** The stream session stored under this ID, even while its createSession runs. */
  default Optional<StreamSession> findSession(UUID sessionId) {
    return getAllSessions().stream()
        .filter(session -> session.getStreamSessionId().equals(sessionId))
        .findFirst();
  }

  /** The stream session of this start, or empty once it ended, also after it started again. */
  default Optional<StreamSession> findSession(StreamSessionRegistration registration) {
    return findSession(registration.streamSessionId())
        .filter(session -> session.getRegistration().equals(registration));
  }

  /**
   * The variant of this start that the player plays, or that it waits for before its first segment.
   * Empty when the server knows none, as for a start that ended.
   */
  default Optional<String> playedVariantOf(StreamSessionRegistration registration) {
    return Optional.empty();
  }

  /** Whether an encoded lower variant runs beside this start's copy, and takes a job slot. */
  default boolean runsALowerVariant(StreamSessionRegistration registration) {
    return false;
  }

  /**
   * System end of one start, which leaves a later start of the same stream session playing. It
   * takes no caller identity; playback sessions, the reaper, cleanup and shutdown use it.
   */
  default void endStreamSession(StreamSessionRegistration registration) {
    endStreamSessions(Set.of(registration));
  }

  /**
   * {@link #endStreamSession} for starts that end together. A cleanup can hang, so before the first
   * one each start is gone and its held requests wake.
   */
  void endStreamSessions(Collection<StreamSessionRegistration> registrations);

  /**
   * System end of a start that no request reached since the cutoff; returns whether it did. {@code
   * close} closes its playback session in the step that removes the stream session, so no request
   * finds the one ended and the other open.
   */
  boolean endSessionIfLastAccessedBefore(
      StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close);

  /** {@link #endSessionIfLastAccessedBefore}, to free space in the segment folder. */
  boolean evictSessionIfLastAccessedBefore(
      StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close);

  /** Whether a connected worker can access the source, so that a stream session can start on it. */
  boolean hasConnectedWorker();

  Collection<StreamSession> getAllSessions();

  int getActiveSessionCount();
}
