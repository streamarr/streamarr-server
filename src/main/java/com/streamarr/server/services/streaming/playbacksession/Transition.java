package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.EndStreamSessions;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Retirement;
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
    return to(state, new NextStep.LookUpCopiedAudioEnd(request, query));
  }

  static Transition askingWhetherItMayStart(
      PlaybackSessionState state, TrackSwitchRequest request) {
    return to(state, new NextStep.AskWhetherItMayStart(request));
  }

  static Transition startingBeside(
      PlaybackSessionState state, StreamSessionRegistration registration) {
    return to(state, new NextStep.StartStreamSession(registration));
  }

  /** Nobody waits for {@code registration}, so no subscriber hears of its end. */
  static Transition endingQuietly(
      PlaybackSessionState state, StreamSessionRegistration registration) {
    return ending(state, Set.of(registration), Announcement.NONE);
  }

  static Transition ending(
      PlaybackSessionState state,
      Set<StreamSessionRegistration> registrations,
      Announcement announcement) {
    return to(state, new EndStreamSessions(registrations, announcement, Optional.empty()));
  }

  /** Another format attempt takes the place of a stream session, or its failure ended playback. */
  static Transition retiring(PlaybackSessionState state, Retirement retirement) {
    var step =
        new EndStreamSessions(Set.of(), Announcement.BEFORE_THE_END, Optional.of(retirement));
    return to(state, step).countingAsAccess();
  }

  Transition countingAsAccess() {
    return new Transition(state, step, true);
  }
}
