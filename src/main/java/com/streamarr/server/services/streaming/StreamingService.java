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
   * answers false while its stream ID is still registered. It waits for no cleanup, and starts no
   * job attempt: a segment request starts its variant at that segment, as after a relocation.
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
        .filter(session -> session.getSessionId().equals(sessionId))
        .findFirst();
  }

  /** The stream session of this start, or empty once it ended, also after it started again. */
  default Optional<StreamSession> findSession(StreamSessionRegistration registration) {
    return findSession(registration.streamSessionId())
        .filter(session -> session.getRegistration().equals(registration));
  }

  /**
   * System destroy of one start, which leaves a later start of the same stream session playing. It
   * takes no caller identity; playback sessions, the reaper, cleanup and shutdown use it.
   */
  void destroySession(StreamSessionRegistration registration);

  /**
   * System destroy of a start that no request reached since the cutoff; returns whether it did.
   * {@code closeOwningPlaybackSession} closes the playback session of the session that it gets, and
   * finishes that before it returns, because the stream ID can start again soon after.
   */
  boolean endSessionIfLastAccessedBefore(
      StreamSessionRegistration registration,
      Instant cutoff,
      Consumer<StreamSession> closeOwningPlaybackSession);

  /** {@link #endSessionIfLastAccessedBefore}, to free space in the segment folder. */
  boolean evictSessionIfLastAccessedBefore(
      StreamSessionRegistration registration,
      Instant cutoff,
      Consumer<StreamSession> closeOwningPlaybackSession);

  Collection<StreamSession> getAllSessions();

  int getActiveSessionCount();
}
