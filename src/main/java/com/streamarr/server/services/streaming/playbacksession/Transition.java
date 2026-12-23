package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import java.util.Set;
import lombok.NonNull;

/** The state after one event, and what the service does next. */
record Transition(@NonNull PlaybackSessionState state, @NonNull NextStep step) {

  static Transition quiet(PlaybackSessionState state) {
    return new Transition(state, new NextStep.DoNothing());
  }

  static Transition announcing(PlaybackSessionState state) {
    return new Transition(state, new NextStep.AnnounceChange());
  }

  /** Nobody waits for {@code registration}, so no subscriber hears of its end. */
  static Transition stoppingQuietly(
      PlaybackSessionState state, StreamSessionRegistration registration) {
    return new Transition(
        state, new NextStep.StopStreamSessions(Set.of(registration), Announcement.NONE));
  }
}
