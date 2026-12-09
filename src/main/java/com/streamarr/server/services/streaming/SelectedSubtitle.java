package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.util.Optional;

/**
 * The subtitle track that a stream session counts as selected (ADR 0097): the viewer's track, else
 * the forced image track in the session audio's language that the subtitle mode shows.
 */
final class SelectedSubtitle {

  private SelectedSubtitle() {}

  /**
   * The mode that applies to {@code choice}: once the viewer turned subtitles off, the mode then.
   */
  static SubtitlePreferenceMode modeFor(SubtitleTrackChoice choice, LanguagePreference preference) {
    return switch (choice) {
      case SubtitleTrackChoice.Off _ -> preference.subtitleModeAfterOff();
      case SubtitleTrackChoice.LanguagePreferences _, SubtitleTrackChoice.AtPosition _ ->
          preference.subtitleMode();
    };
  }

  static Optional<StreamInfo> of(
      MediaProbe probe, SubtitleTrackChoice choice, SubtitlePreferenceMode mode) {
    return switch (choice) {
      case SubtitleTrackChoice.AtPosition(var position) -> probe.subtitleTrackAt(position);
      case SubtitleTrackChoice.LanguagePreferences _, SubtitleTrackChoice.Off _ ->
          forcedImageTrack(probe, mode);
    };
  }

  // The client shows a forced text track in the audio's language (streamarr/streamarr-web#258).
  static Optional<StreamInfo> forcedImageTrack(MediaProbe probe, SubtitlePreferenceMode mode) {
    if (mode == SubtitlePreferenceMode.OFF
        || probe.hasForcedTextSubtitleInTheSessionAudioLanguage()) {
      return Optional.empty();
    }

    return probe.forcedImageSubtitleInTheSessionAudioLanguage();
  }
}
