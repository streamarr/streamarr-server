package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Optional;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/** What the service does after an event changed a playback session, without its lock. */
sealed interface NextStep {

  record DoNothing() implements NextStep {}

  /** Subscribers read the playback session again. */
  record AnnounceChange() implements NextStep {}

  /** Stops {@code registrations}, and last, after the announcement too, what retires. */
  @Builder
  record StopStreamSessions(
      @NonNull Set<StreamSessionRegistration> registrations,
      @NonNull Announcement announcement,
      @NonNull Optional<Retirement> retirement)
      implements NextStep {}

  /**
   * Stops {@code retired}, which can hold the transcode slot that its {@code successor} needs, and
   * then starts that one. Nothing succeeds a stream session whose failure ended playback.
   */
  record Retirement(
      @NonNull StreamSessionRegistration retired,
      @NonNull Optional<StreamSessionRegistration> successor) {}

  enum Announcement {
    NONE,
    /** A stop can hang, so subscribers hear of the change first. */
    BEFORE_THE_STOPS
  }
}
