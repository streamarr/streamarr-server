package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import lombok.Builder;
import lombok.NonNull;

/**
 * The {@code streamSession} that a track switch or a recovery replaced, on the choice it played,
 * and whether it was a switch's stream session that stored no media segment.
 */
@Builder
record RetiredStreamSession(
    @NonNull StreamSessionFacts streamSession,
    @NonNull PlayingChoice playing,
    boolean startingTrackSwitch)
    implements StreamSessionRole {

  /** The output that it played. */
  StreamSessionOutput output() {
    return StreamSessionOutput.of(streamSession);
  }
}
