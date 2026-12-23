package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session whose place another format attempt took: the output and the choice that it
 * played, and whether it was a switch's stream session that stored no media segment.
 */
@Builder
record RetiredStreamSession(
    // Empty while it still started. The worker's report of a failure then brings the output.
    @NonNull Optional<StreamSessionOutput> output,
    @NonNull PlayingChoice playing,
    boolean startingTrackSwitch) {

  /** The stream session of a switch that ended beside what plays on {@code playing}. */
  static RetiredStreamSession ofAGivenUpSwitch(@NonNull PlayingChoice playing) {
    return builder().output(Optional.empty()).playing(playing).startingTrackSwitch(true).build();
  }
}
