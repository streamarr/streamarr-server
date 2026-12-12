package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.SessionMedia;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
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
public class SessionMediaChooser implements SessionMedia.Chooser {

  @NonNull private final PlaybackLanguagePreferences languagePreferences;
  @NonNull private final SubtitleRenditionSource subtitleRenditions;

  // The client's choices come first, then the language preference for the file.
  @Override
  public SessionMedia chooseFor(
      CreateStreamSessionCommand command, MediaFile file, MediaProbe probe) {
    var preference =
        languagePreferences.languagePreferenceFor(command.identity().profileId(), file);
    var sessionProbe = withSessionAudio(probe, command, preference);
    var subtitles = subtitleRenditions.subtitlesOf(file, sessionProbe);
    var startingSubtitleRendition =
        new StartingSubtitleRendition(subtitles.renditions(), sessionProbe)
            .chosenFor(command, preference);
    var mode = SelectedSubtitle.modeFor(command.subtitleTrackChoice(), preference);
    // A text rendition that starts takes the place of the forced track.
    var selectedSubtitle = Optional.<StreamInfo>empty();
    if (startingSubtitleRendition.isEmpty()) {
      selectedSubtitle = SelectedSubtitle.of(sessionProbe, command.subtitleTrackChoice(), mode);
    }

    return SessionMedia.builder()
        .probe(sessionProbe)
        .subtitles(subtitles)
        .startingSubtitleRendition(startingSubtitleRendition)
        .selectedSubtitle(selectedSubtitle)
        .subtitleMode(mode)
        .subtitleModeAfterOff(preference.subtitleModeAfterOff())
        .build();
  }

  // A new choice wins. An earlier rendition can be the Profile's default, with no explicit
  // position. Restore its stream even if the language preference has changed (ADR 0106).
  private static MediaProbe withSessionAudio(
      MediaProbe probe, CreateStreamSessionCommand command, LanguagePreference preference) {
    var position = command.audioTrackPosition();
    if (position.isPresent()) {
      return probe.withSessionAudioTrackAt(position.getAsInt());
    }

    var admitted =
        command
            .chosenRendition()
            .flatMap(
                rendition ->
                    probe.audioStreams().stream()
                        .filter(stream -> stream.index() == rendition.streamIndex())
                        .findFirst());
    if (admitted.isPresent()) {
      return probe.withSessionAudioStream(admitted.get());
    }

    var languages = new ArrayList<Language>();
    Optional.ofNullable(command.options().audioLanguage()).ifPresent(languages::add);
    languages.addAll(preference.audioLanguages());
    return probe.withSessionAudio(languages);
  }
}
