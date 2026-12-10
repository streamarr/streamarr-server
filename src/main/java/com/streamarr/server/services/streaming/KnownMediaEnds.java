package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import java.time.Duration;
import java.util.Comparator;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The media ends that a playback session knows, kept apart. {@code chosenEnd} is the end that later
 * format attempts fix for the chosen audio track (ADR 0064). {@code foundEnd} is where every source
 * stream ended, once a copy that ran short found it, which bounds every audio track (ADR 0107).
 */
record KnownMediaEnds(@NonNull Optional<Duration> chosenEnd, @NonNull Optional<Duration> foundEnd) {

  static KnownMediaEnds none() {
    return new KnownMediaEnds(Optional.empty(), Optional.empty());
  }

  /** The end that a new stream session fixes: the chosen end, never past the found end. */
  Optional<Duration> fixedMediaEnd() {
    return Stream.concat(chosenEnd.stream(), foundEnd.stream()).min(Comparator.naturalOrder());
  }

  /** The end that the stream session that became current fixed for its audio track. */
  KnownMediaEnds withTheChosenEndOf(@NonNull StreamSession current) {
    return new KnownMediaEnds(current.getFixedMediaEnd(), foundEnd);
  }

  /** The end that a failed stream session fixed, when no end is chosen yet. */
  KnownMediaEnds orTheChosenEndOf(@NonNull StreamSession failed) {
    return new KnownMediaEnds(chosenEnd.or(failed::getFixedMediaEnd), foundEnd);
  }

  /** Where every source stream of the replaced stream session ended, once its copy found it. */
  KnownMediaEnds withEndsFoundBy(@NonNull StreamSession replaced) {
    var found =
        replaced.getShortCopy().filter(ShortCopy::everySourceStreamEnded).map(ShortCopy::mediaEnd);
    return new KnownMediaEnds(chosenEnd, found.or(() -> foundEnd));
  }

  /** An audio switch's new track has no chosen end: the found end alone bounds it. */
  KnownMediaEnds forAnotherAudioTrack() {
    return new KnownMediaEnds(foundEnd, foundEnd);
  }

  /**
   * A rendition audio track keeps the end of the stream session only when the stream session plays
   * it, because a stream session for another track chooses that track's end (ADR 0064).
   */
  KnownMediaEnds forTheRenditionAudioTrack(@NonNull StreamSession playing, int trackPosition) {
    var sessionTrack = playing.getMediaProbe().sessionAudioTrackPosition();
    if (!sessionTrack.equals(OptionalInt.of(trackPosition))) {
      return new KnownMediaEnds(Optional.empty(), foundEnd);
    }

    return new KnownMediaEnds(playing.getFixedMediaEnd(), foundEnd);
  }

  /** A failed audio switch's earlier track takes back its chosen end. The found end stays. */
  KnownMediaEnds backToTheChosenEndOf(@NonNull KnownMediaEnds earlier) {
    return new KnownMediaEnds(earlier.chosenEnd, foundEnd);
  }
}
