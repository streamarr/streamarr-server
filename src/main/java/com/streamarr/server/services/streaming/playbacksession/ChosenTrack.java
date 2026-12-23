package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;

/** The track that the viewer chose, which a replacement and every later format attempt play. */
sealed interface ChosenTrack {
  /** The viewer's position, where the replacement starts. */
  Duration position();

  /**
   * The audio track at {@code trackPosition} among the file's audio tracks, counting from 0. The
   * replacement starts at the viewer's {@code position}. Once admitted, its encoded rendition
   * distinguishes that choice from a copy of the same track.
   */
  record Audio(
      int trackPosition, @NonNull Duration position, @NonNull Optional<AudioRendition> encoded)
      implements ChosenTrack {
    Audio(int trackPosition, @NonNull Duration position) {
      this(trackPosition, position, Optional.empty());
    }
  }

  /**
   * The subtitle track that {@code choice} names, or none when it is Off. The replacement starts at
   * the viewer's {@code position}.
   */
  record Subtitle(SubtitleTrackChoice choice, Duration position) implements ChosenTrack {}
}
