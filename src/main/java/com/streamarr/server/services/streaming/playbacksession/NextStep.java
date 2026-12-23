package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Set;
import lombok.NonNull;

/** What the service does after an event changed a playback session, without its lock. */
sealed interface NextStep {

  record DoNothing() implements NextStep {}

  /** Subscribers read the playback session again. */
  record AnnounceChange() implements NextStep {}

  record StopStreamSessions(
      @NonNull Set<StreamSessionRegistration> registrations, @NonNull Announcement announcement)
      implements NextStep {}

  enum Announcement {
    NONE,
    /** A stop can hang, so subscribers hear of the change first. */
    BEFORE_THE_STOPS
  }
}
