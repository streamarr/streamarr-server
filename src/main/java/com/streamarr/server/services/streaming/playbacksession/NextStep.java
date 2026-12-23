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

  /**
   * Asks {@code query} and tells the playback session of {@code request} again, with the answer.
   * The look-up reads what the workers encode, so no event waits for it.
   */
  record LookUpWhereTheCopiedAudioEnds(
      @NonNull TrackSwitchRequest.Audio request, @NonNull CopiedAudioEndQuery query)
      implements NextStep {}

  /** Starts {@code registration} beside what plays. */
  record StartStreamSession(@NonNull StreamSessionRegistration registration) implements NextStep {}

  /** Stops {@code registrations}, and last, after the announcement too, what retires. */
  @Builder
  record StopStreamSessions(
      @NonNull Set<StreamSessionRegistration> registrations,
      @NonNull Announcement announcement,
      @NonNull Optional<Retirement> retirement)
      implements NextStep {

    public StopStreamSessions {
      if (registrations.isEmpty() && retirement.isEmpty()) {
        throw new IllegalArgumentException("A step that stops stream sessions names one");
      }

      if (announcement == Announcement.NONE && retirement.isPresent()) {
        throw new IllegalArgumentException(
            "Subscribers hear that another format attempt follows or that playback ended");
      }
    }
  }

  /**
   * Stops {@code retired}, which can hold the transcode slot that its {@code successor} needs, and
   * then starts that one. Nothing succeeds a stream session whose failure ended playback.
   */
  record Retirement(
      @NonNull StreamSessionRegistration retired,
      @NonNull Optional<StreamSessionRegistration> successor,
      @NonNull Place place) {}

  enum Place {
    /** The call that waits for a switch's answer goes on with what the switch started. */
    IN_THE_CALL,
    /** No call waits for it. */
    ON_THE_EXECUTOR
  }

  enum Announcement {
    NONE,
    /** A stop can hang, so subscribers hear of the change first. */
    BEFORE_THE_STOPS,
    /** A switch ended, and so has the stream session that it replaced or gave up. */
    AFTER_THE_STOPS
  }
}
