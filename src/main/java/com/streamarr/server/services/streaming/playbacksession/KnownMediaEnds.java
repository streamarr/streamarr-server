package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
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

  boolean sourceEndedAtOrBefore(@NonNull Duration position) {
    return foundEnd.filter(end -> position.compareTo(end) >= 0).isPresent();
  }

  /** An audio switch's new track has no chosen end yet: its stream session chooses one. */
  KnownMediaEnds forAnotherAudioTrack() {
    return new KnownMediaEnds(Optional.empty(), foundEnd);
  }

  /** An encoded rendition plays to the end of its group, including any silence (ADR 0043). */
  KnownMediaEnds forTheEncodedRendition(@NonNull StreamSession playing) {
    return new KnownMediaEnds(Optional.of(playing.getMediaEnd()), foundEnd);
  }

  /** A new default without a chosen encode chooses its own end (ADR 0064). */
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
