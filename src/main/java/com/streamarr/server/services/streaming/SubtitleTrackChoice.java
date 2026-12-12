package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.util.Optional;

/**
 * The viewer's subtitle choice that a stream session and every format attempt after it play: the
 * Profile's preferences choose, no track plays, or the track at a position among every subtitle
 * track of the file, counting from 0.
 */
public sealed interface SubtitleTrackChoice {

  /** The Profile's subtitle languages choose the starting track (ADR 0096). */
  record LanguagePreferences() implements SubtitleTrackChoice {}

  /** No subtitle track starts, whatever the Profile's subtitle languages say. */
  record Off() implements SubtitleTrackChoice {}

  /** The subtitle track at {@code position}, counting from 0 among every subtitle track. */
  record AtPosition(int position) implements SubtitleTrackChoice {}

  // The client shows a forced text track in the audio's language (streamarr/streamarr-web#258).
  static Optional<StreamInfo> forcedImageTrack(MediaProbe probe, SubtitlePreferenceMode mode) {
    if (mode == SubtitlePreferenceMode.OFF
        || probe.hasForcedTextSubtitleInTheSessionAudioLanguage()) {
      return Optional.empty();
    }

    return probe.forcedImageSubtitleInTheSessionAudioLanguage();
  }
}
