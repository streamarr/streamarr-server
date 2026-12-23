package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import lombok.NonNull;

/** What follows a format failure of a playback session's current format attempt. */
sealed interface NextFormatAttempt {
  /**
   * Another format attempt does with the video what {@code constraint} still allows. It plays
   * {@code whenCopying} when one capability entry accepts the copy, or else {@code whenEncoding}.
   */
  record Another(
      @NonNull VideoFormatConstraint constraint,
      @NonNull PlayingChoice whenCopying,
      @NonNull PlayingChoice whenEncoding)
      implements NextFormatAttempt {

    static Another encoding(@NonNull PlayingChoice choice) {
      return new Another(VideoFormatConstraint.ENCODE_ONLY, choice, choice);
    }

    /** Why it starts after {@code failed}, as its decision shows. */
    DecisionReason causeAfter(@NonNull FailedFormatAttempt failed) {
      return constraint == VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE
          ? DecisionReason.DOLBY_VISION_COPY_FAILED
          : failed.causeOfTheNext();
    }
  }

  /** The playback session ends with this failure. */
  record Fail(@NonNull PlaybackSessionFailure reason) implements NextFormatAttempt {}
}
