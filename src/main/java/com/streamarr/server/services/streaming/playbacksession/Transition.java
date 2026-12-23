package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Retirement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.StopStreamSessions;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;

/**
 * The state after one event, and what the service does next. One that {@code countsAsAccess} keeps
 * the playback session open for another retention, as the client's access does.
 */
record Transition(
    @NonNull PlaybackSessionState state, @NonNull NextStep step, boolean countsAsAccess) {

  static Transition quiet(PlaybackSessionState state) {
    return new Transition(state, new NextStep.DoNothing(), false);
  }

  static Transition announcing(PlaybackSessionState state) {
    return new Transition(state, new NextStep.AnnounceChange(), false);
  }

  static Transition startingBeside(
      PlaybackSessionState state, StreamSessionRegistration registration) {
    return new Transition(state, new NextStep.StartStreamSession(registration), false);
  }

  /** Nobody waits for {@code registration}, so no subscriber hears of its end. */
  static Transition stoppingQuietly(
      PlaybackSessionState state, StreamSessionRegistration registration) {
    return stopping(state, Set.of(registration), Announcement.NONE);
  }

  static Transition stopping(
      PlaybackSessionState state,
      Set<StreamSessionRegistration> registrations,
      Announcement announcement) {
    return new Transition(
        state, new StopStreamSessions(registrations, announcement, Optional.empty()), false);
  }

  /** Another format attempt takes the place of a stream session, or its failure ended playback. */
  static Transition retiring(PlaybackSessionState state, Retirement retirement) {
    return new Transition(
        state,
        new StopStreamSessions(Set.of(), Announcement.BEFORE_THE_STOPS, Optional.of(retirement)),
        true);
  }
}
