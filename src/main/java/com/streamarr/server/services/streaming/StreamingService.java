package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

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
   * Holds a stream session that this process rebuilt from its signed decisions (ADR 0119), and
   * answers false while its stream ID is still registered or awaits cleanup. It starts no job
   * attempt: a segment request starts its variant at that segment, as after a relocation.
   */
  boolean startAgain(StreamSession session);

  /**
   * Empty when the stream session is missing, ends before the request counts as an access of it, or
   * live playback authority denies it. Throws {@link AuthorizationUnavailableException} when no
   * authority decision could be made.
   */
  Optional<StreamSession> accessSession(PlaybackRequest request);

  /** The stream session stored under this ID, even while its createSession runs. */
  default Optional<StreamSession> findSession(UUID sessionId) {
    return getAllSessions().stream()
        .filter(session -> session.getSessionId().equals(sessionId))
        .findFirst();
  }

  /** System destroy — no caller identity; reserved for the reaper, cleanup, and shutdown. */
  void destroySession(UUID sessionId);

  /**
   * System destroy of a session that no request reached since the cutoff; returns whether it did.
   * {@code closeOwningPlaybackSession} closes the playback session of the session that it gets, and
   * finishes that before it returns, because the stream ID can start again soon after.
   */
  boolean endSessionIfLastAccessedBefore(
      UUID sessionId, Instant cutoff, Consumer<StreamSession> closeOwningPlaybackSession);

  /** {@link #endSessionIfLastAccessedBefore}, to free space in the segment folder. */
  boolean evictSessionIfLastAccessedBefore(
      UUID sessionId, Instant cutoff, Consumer<StreamSession> closeOwningPlaybackSession);

  /**
   * Owner-checked destroy. A wrong-owner call is a silent no-op by design: an unowned session must
   * be indistinguishable from a missing one to conceal its existence.
   */
  void destroySession(UUID sessionId, UUID profileId);

  Collection<StreamSession> getAllSessions();

  int getActiveSessionCount();
}
