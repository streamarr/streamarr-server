package com.streamarr.server.services.streaming;

import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * The audio track, the subtitle choice and the start position that the viewer chose, which every
 * later format attempt of a playback session plays. An empty audio track lets the stream session
 * choose one.
 */
record ViewerChoices(
    @NonNull OptionalInt audioTrackPosition,
    @NonNull SubtitleTrackChoice subtitleTrackChoice,
    @NonNull Optional<Duration> startPosition) {

  /** The choices that a playback session starts on, before the viewer switches a track. */
  static ViewerChoices startingOn(
      @NonNull SubtitleTrackChoice subtitleTrackChoice, @NonNull Optional<Duration> startPosition) {
    return new ViewerChoices(OptionalInt.empty(), subtitleTrackChoice, startPosition);
  }

  /** The subtitle choice that a switch at the viewer's {@code position} made. */
  ViewerChoices withSubtitleTrack(@NonNull SubtitleTrackChoice choice, @NonNull Duration position) {
    return new ViewerChoices(audioTrackPosition, choice, Optional.of(position));
  }

  /** The audio track that a switch at the viewer's {@code position} chose. */
  ViewerChoices withAudioTrack(int trackPosition, @NonNull Duration position) {
    return new ViewerChoices(
        OptionalInt.of(trackPosition), subtitleTrackChoice, Optional.of(position));
  }

  /**
   * A subtitle choice that the current stream session already plays, so no format attempt starts.
   */
  ViewerChoices withSubtitleTrack(@NonNull SubtitleTrackChoice choice) {
    return new ViewerChoices(audioTrackPosition, choice, startPosition);
  }

  /** An audio track that the current stream session already plays, so no format attempt starts. */
  ViewerChoices withAudioTrack(int trackPosition) {
    return new ViewerChoices(OptionalInt.of(trackPosition), subtitleTrackChoice, startPosition);
  }

  ViewerChoices startingAt(@NonNull Duration position) {
    return new ViewerChoices(audioTrackPosition, subtitleTrackChoice, Optional.of(position));
  }

  ViewerChoices withoutStartPosition() {
    return new ViewerChoices(audioTrackPosition, subtitleTrackChoice, Optional.empty());
  }

  /**
   * These choices with the {@code earlier} choice of the switched track put back, or empty when the
   * viewer no longer chooses the switched track. Every other choice stays (ADR 0106).
   */
  Optional<ViewerChoices> withoutTheTrackOf(
      @NonNull ChosenTrack track, @NonNull ViewerChoices earlier) {
    if (!chooses(track)) {
      return Optional.empty();
    }

    return Optional.of(
        switch (track) {
          case ChosenTrack.Audio _ ->
              new ViewerChoices(earlier.audioTrackPosition, subtitleTrackChoice, startPosition);
          case ChosenTrack.Subtitle _ ->
              new ViewerChoices(audioTrackPosition, earlier.subtitleTrackChoice, startPosition);
        });
  }

  private boolean chooses(ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio(var trackPosition, var _) ->
          audioTrackPosition.equals(OptionalInt.of(trackPosition));
      case ChosenTrack.Subtitle(var choice, var _) -> subtitleTrackChoice.equals(choice);
    };
  }
}
