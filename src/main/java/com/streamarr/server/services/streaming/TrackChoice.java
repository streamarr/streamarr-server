package com.streamarr.server.services.streaming;

import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;

/** The tracks that later format attempts play, as a switch found them. */
record TrackChoice(
    OptionalInt audioTrackPosition,
    SubtitleTrackChoice subtitleTrackChoice,
    Optional<Duration> fixedMediaEnd) {

  static TrackChoice of(PlaybackSession playback) {
    return new TrackChoice(
        playback.audioTrackPosition, playback.subtitleTrackChoice, playback.fixedMediaEnd);
  }

  // Puts back only what the switch changed for its own track, and only while the viewer still
  // chooses the switched track.
  void restoreTo(PlaybackSession playback, ChosenTrack track) {
    if (!isStillChosen(playback, track)) {
      return;
    }

    switch (track) {
      case ChosenTrack.Audio _ -> {
        playback.audioTrackPosition = audioTrackPosition;
        playback.fixedMediaEnd = fixedMediaEnd;
      }
      case ChosenTrack.Subtitle _ -> playback.subtitleTrackChoice = subtitleTrackChoice;
    }
  }

  private static boolean isStillChosen(PlaybackSession playback, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio(var trackPosition, var _) ->
          playback.audioTrackPosition.equals(OptionalInt.of(trackPosition));
      case ChosenTrack.Subtitle(var choice, var _) -> playback.subtitleTrackChoice.equals(choice);
    };
  }
}
