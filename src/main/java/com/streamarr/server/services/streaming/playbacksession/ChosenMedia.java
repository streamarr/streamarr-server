package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.With;

/**
 * What every later format attempt plays: the viewer's {@code choices}, which hold the start
 * position until playback moves from it, and the media {@code ends} that the playback session
 * knows.
 */
@With(AccessLevel.PRIVATE)
record ChosenMedia(@NonNull ViewerChoices choices, @NonNull KnownMediaEnds ends) {

  static ChosenMedia startingOn(@NonNull ViewerChoices choices) {
    return new ChosenMedia(choices, KnownMediaEnds.none());
  }

  /** Every later format attempt plays the track from the viewer's position. */
  ChosenMedia choosing(@NonNull ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio(var trackPosition, var position, _) ->
          new ChosenMedia(
              choices.withAudioTrack(trackPosition, position), ends.forAnotherAudioTrack());
      case ChosenTrack.Subtitle(var choice, var position) ->
          withChoices(choices.withSubtitleTrack(choice, position));
    };
  }

  /** The current stream session already plays the subtitle {@code choice}. */
  ChosenMedia choosing(@NonNull SubtitleTrackChoice choice) {
    return withChoices(choices.withSubtitleTrack(choice));
  }

  /**
   * The player plays another audio rendition of {@code playing}. A confirmed encode keeps padding
   * the playlist even if the next worker multiplexes the audio.
   */
  ChosenMedia choosing(
      @NonNull AudioTrackNeed.AnotherRendition rendition, @NonNull StreamSessionFacts playing) {
    var trackPosition = rendition.track().trackPosition();
    var chosen = choices.withAudioTrack(trackPosition);
    var encoded =
        renditionToKeep(rendition, playing)
            .filter(kept -> kept.decision().mode() == AudioMode.TRANSCODE);
    if (encoded.isEmpty()) {
      return new ChosenMedia(chosen, ends.forTheRenditionAudioTrack(playing, trackPosition));
    }

    return new ChosenMedia(
        chosen.toBuilder().chosenRendition(encoded).build(), ends.forTheEncodedRendition(playing));
  }

  // Confirming the same rendition by position keeps its admitted delivery too.
  private Optional<AudioRendition> renditionToKeep(
      AudioTrackNeed.AnotherRendition rendition, StreamSessionFacts playing) {
    var selected = choices.audioTrackPosition();
    var previous =
        selected.isPresent() ? selected : playing.mediaProbe().sessionAudioTrackPosition();
    if (!previous.equals(OptionalInt.of(rendition.track().trackPosition()))) {
      return rendition.named();
    }

    return rendition.named().or(choices::chosenRendition);
  }

  ChosenMedia startingAt(@NonNull Duration position) {
    return withChoices(choices.startingAt(position));
  }

  /**
   * Once the player reports that playback moved from the start position in any format attempt, the
   * client seeks the replacement itself, so the replacement starts at the beginning of the media.
   */
  ChosenMedia withoutStartPosition() {
    return choices.startPosition().isEmpty() ? this : withChoices(choices.withoutStartPosition());
  }

  /** A copy can find where every source stream ended while it plays (ADR 0107). */
  ChosenMedia withTheEndFoundBy(@NonNull Optional<ShortCopy> shortCopy) {
    return withEnds(ends.withTheEndFoundBy(shortCopy));
  }

  /**
   * The stream session that becomes current fixes the end. It can pad its default with an encode
   * different from the original rendition, and later ones keep the delivery that it started.
   */
  ChosenMedia admittedBy(@NonNull StreamSessionFacts adopted) {
    var encoded = encodedDefaultRenditionOf(adopted);
    if (encoded.isEmpty() || !playsTheChosenAudio(adopted)) {
      return withEnds(ends.withTheChosenEndOf(adopted));
    }

    return new ChosenMedia(
        choices.toBuilder().chosenRendition(encoded).build(), ends.forTheEncodedRendition(adopted));
  }

  private static Optional<AudioRendition> encodedDefaultRenditionOf(StreamSessionFacts adopted) {
    return adopted
        .audioRenditions()
        .map(group ->
            new AudioRendition(group.defaultTrackStreamIndex(), group.defaultTrackDecision()))
        .filter(rendition -> rendition.decision().mode() == AudioMode.TRANSCODE);
  }

  /** Recovery keeps the end of a failed stream session only for the audio track that it played. */
  ChosenMedia keepingTheEndOf(@NonNull StreamSessionFacts failed) {
    return playsTheChosenAudio(failed) ? withEnds(ends.orTheChosenEndOf(failed)) : this;
  }

  private boolean playsTheChosenAudio(StreamSessionFacts streamSession) {
    var chosenAudio = choices.audioTrackPosition();
    return chosenAudio.isEmpty()
        || chosenAudio.equals(streamSession.mediaProbe().sessionAudioTrackPosition());
  }

  /**
   * A failed switch puts back only the track that it switched, and only while the viewer still
   * chooses that track.
   */
  ChosenMedia withTheEarlierTrackOf(@NonNull OpenTrackSwitch failed) {
    return failed
        .earlierChoicesInPlaceOf(choices)
        .map(earlier -> new ChosenMedia(earlier, failed.earlierEndsInPlaceOf(ends)))
        .orElse(this);
  }
}
