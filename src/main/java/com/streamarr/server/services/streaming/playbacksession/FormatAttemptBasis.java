package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a playback session holds when it plans a stream session and when it starts one. The software
 * continuation, the encode choice and the copy without lower variants are the current attempt's.
 */
@Builder(toBuilder = true)
record FormatAttemptBasis(
    @NonNull StartPlaybackSessionCommand command,
    @NonNull PlayingChoice playing,
    @NonNull PlayingChoice encodeChoice,
    @NonNull Optional<SoftwareContinuation> softwareContinuation,
    boolean withoutLowerVariants,
    @NonNull ChosenMedia chosenMedia,
    @NonNull FormatFailureHistory formatFailureHistory) {

  static FormatAttemptBasisBuilder on(
      @NonNull PlaybackSessionOrigin origin, @NonNull CurrentFormatAttempt current) {
    return builder()
        .command(origin.command().orElseThrow())
        .playing(current.choice())
        .encodeChoice(current.encodeChoice())
        .softwareContinuation(current.softwareContinuation())
        .withoutLowerVariants(current.withoutLowerVariants());
  }
}
