package com.streamarr.server.services.streaming;

import java.time.Duration;

/** The track that the viewer chose, which a replacement and every later format attempt play. */
sealed interface ChosenTrack {
  /** The viewer's position, where the replacement starts. */
  Duration position();

  /**
   * The audio track at {@code trackPosition} among the file's audio tracks, counting from 0. The
   * replacement starts at the viewer's {@code position}.
   */
  record Audio(int trackPosition, Duration position) implements ChosenTrack {}

  /**
   * The subtitle track that {@code choice} names, or none when it is Off. The replacement starts at
   * the viewer's {@code position}.
   */
  record Subtitle(SubtitleTrackChoice choice, Duration position) implements ChosenTrack {}
}
