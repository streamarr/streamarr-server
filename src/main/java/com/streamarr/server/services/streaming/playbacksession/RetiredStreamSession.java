package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;
import lombok.With;

/** A stream session whose place another format attempt took, or which gave way to what plays. */
@Builder
record RetiredStreamSession(
    // Empty while it still started. Its start or the worker's report of a failure brings it.
    @With @NonNull Optional<StreamSessionOutput> output,
    @NonNull PlayingChoice playing,
    @NonNull FormerRole formerRole) {

  /** What it did until it retired. */
  enum FormerRole {
    PLAYED,
    STARTED,
    /** It took the place of what played for a track switch, and stored no media segment. */
    STARTED_A_SWITCH,
    /** It started beside what plays for a track switch that was given up. */
    STARTED_BESIDE
  }

  /** The stream session of a switch that ended beside what plays on {@code playing}. */
  static RetiredStreamSession ofAGivenUpSwitch(@NonNull PlayingChoice playing) {
    return builder()
        .output(Optional.empty())
        .playing(playing)
        .formerRole(FormerRole.STARTED_BESIDE)
        .build();
  }

  /**
   * Whether {@code failure} counts against the format of its output. The client cannot judge a
   * format that never played, and a switch that failed as it started changed none (ADR 0106).
   */
  boolean countsAgainstItsFormat(@NonNull StreamSessionFailure failure) {
    return switch (formerRole) {
      case PLAYED -> true;
      case STARTED -> !(failure instanceof StreamSessionFailure.ClientReportedFormatError);
      case STARTED_A_SWITCH -> !failure.returnsAStartingTrackSwitch();
      case STARTED_BESIDE -> false;
    };
  }
}
