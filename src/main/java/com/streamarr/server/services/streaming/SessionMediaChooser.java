package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import java.util.ArrayList;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Chooses by language what a new stream session plays: its audio track, the file's subtitles and
 * the subtitle rendition that playback starts on (ADR 0096).
 */
@Service
@RequiredArgsConstructor
public class SessionMediaChooser {

  @NonNull private final PlaybackLanguagePreferences languagePreferences;
  @NonNull private final SubtitleRenditionSource subtitleRenditions;

  // The client's choices come first, then the language preference for the file.
  SessionMedia chooseFor(CreateStreamSessionCommand command, MediaFile file, MediaProbe probe) {
    var preference =
        languagePreferences.languagePreferenceFor(command.identity().profileId(), file);
    var sessionProbe = withSessionAudio(probe, command, preference);
    var subtitles = subtitleRenditions.subtitlesOf(command.mediaFileId(), sessionProbe);
    return new SessionMedia(
        sessionProbe,
        subtitles,
        new StartingSubtitleRendition(subtitles.renditions(), sessionProbe)
            .chosenFor(command.options(), preference));
  }

  // A track the viewer switched to, else the session's own language, then the Profile's
  // preferences for the file (ADR 0043).
  private static MediaProbe withSessionAudio(
      MediaProbe probe, CreateStreamSessionCommand command, LanguagePreference preference) {
    var position = command.audioTrackPosition();
    if (position.isPresent()) {
      return probe.withSessionAudioTrackAt(position.getAsInt());
    }

    var languages = new ArrayList<Language>();
    Optional.ofNullable(command.options().audioLanguage()).ifPresent(languages::add);
    languages.addAll(preference.audioLanguages());
    return probe.withSessionAudio(languages);
  }
}
