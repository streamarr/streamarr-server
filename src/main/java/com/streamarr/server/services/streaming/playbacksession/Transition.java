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

  static Transition to(PlaybackSessionState state, NextStep step) {
    return new Transition(state, step, false);
  }

  static Transition quiet(PlaybackSessionState state) {
    return to(state, new NextStep.DoNothing());
  }

  static Transition announcing(PlaybackSessionState state) {
    return to(state, new NextStep.AnnounceChange());
  }

  static Transition lookingUp(
      PlaybackSessionState state, TrackSwitchRequest.Audio request, CopiedAudioEndQuery query) {
    return new Transition(state, new NextStep.LookUpWhereTheCopiedAudioEnds(request, query), false);
  }

  static Transition startingBeside(
      PlaybackSessionState state, StreamSessionRegistration registration) {
    return to(state, new NextStep.StartStreamSession(registration));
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
    return to(state, new StopStreamSessions(registrations, announcement, Optional.empty()));
  }

  /** Another format attempt takes the place of a stream session, or its failure ended playback. */
  static Transition retiring(PlaybackSessionState state, Retirement retirement) {
    var step =
        new StopStreamSessions(Set.of(), Announcement.BEFORE_THE_STOPS, Optional.of(retirement));
    return to(state, step).countingAsAccess();
  }

  Transition countingAsAccess() {
    return new Transition(state, step, true);
  }
}
