package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The subtitle rendition that a stream session starts on: none once the viewer turned subtitles
 * off, the track that the viewer switched to, else a full track in the client's subtitle language,
 * or under ALWAYS in the preference's languages and then the file's default track's (ADR 0096).
 */
final class StartingSubtitleRendition {

  private final List<SubtitleRendition> renditions;
  private final List<SubtitleRendition> fullRenditions;
  private final List<SubtitleRendition> forcedRenditions;
  private final Optional<Language> fileDefaultLanguage;
  private final Optional<Language> sessionAudioLanguage;
  private final MediaProbe probe;

  StartingSubtitleRendition(List<SubtitleRendition> renditions, MediaProbe probe) {
    this.renditions = renditions;
    this.probe = probe;
    fullRenditions = renditions.stream().filter(rendition -> !rendition.forced()).toList();
    forcedRenditions = renditions.stream().filter(SubtitleRendition::forced).toList();
    fileDefaultLanguage = probe.defaultSubtitleLanguage();
    // The session plays the first audio stream that the probe lists.
    sessionAudioLanguage =
        probe.audioStreams().stream()
            .findFirst()
            .flatMap(stream -> stream.language().flatMap(Language::ofFileCode));
  }

  // The viewer may switch to any track, a forced one too. A track that the stream session does not
  // serve leaves the choice to the languages.
  Optional<SubtitleRendition> chosenFor(
      CreateStreamSessionCommand command, LanguagePreference preference) {
    return switch (command.subtitleTrackChoice()) {
      case SubtitleTrackChoice.Off _ -> Optional.empty();
      // An encode draws the image track into the video, so no text rendition starts beside it.
      case SubtitleTrackChoice.AtPosition(var position)
          when probe.burnedInSubtitleAt(position).isPresent() ->
          Optional.empty();
      case SubtitleTrackChoice.AtPosition(var position) ->
          atPosition(position).or(() -> chosenByLanguage(command.options(), preference));
      case SubtitleTrackChoice.LanguagePreferences _ ->
          chosenByLanguage(command.options(), preference);
    };
  }

  // The track that a client switches to once the extraction finishes: the languages' full track,
  // else a forced track in the language of the session's audio unless the mode is OFF (ADR 0096).
  Optional<SubtitleRendition> preferredFor(
      StreamingOptions options, LanguagePreference preference) {
    return chosenByLanguage(options, preference).or(() -> forcedInSessionAudio(preference));
  }

  private Optional<SubtitleRendition> forcedInSessionAudio(LanguagePreference preference) {
    if (preference.subtitleMode() == SubtitlePreferenceMode.OFF) {
      return Optional.empty();
    }

    return sessionAudioLanguage.flatMap(this::forcedTrackIn);
  }

  private Optional<SubtitleRendition> atPosition(int position) {
    return renditions.stream().filter(rendition -> rendition.position() == position).findFirst();
  }

  private Optional<SubtitleRendition> chosenByLanguage(
      StreamingOptions options, LanguagePreference preference) {
    var fromClient = Optional.ofNullable(options.subtitleLanguage()).flatMap(this::fullTrackIn);
    if (fromClient.isPresent() || preference.subtitleMode() != SubtitlePreferenceMode.ALWAYS) {
      return fromClient;
    }

    return Stream.concat(preference.subtitleLanguages().stream(), fileDefaultLanguage.stream())
        .flatMap(language -> fullTrackIn(language).stream())
        .findFirst();
  }

  // A track in the language itself wins over one in its base language, as the audio match does.
  private Optional<SubtitleRendition> fullTrackIn(Language language) {
    return trackIn(fullRenditions, language);
  }

  private Optional<SubtitleRendition> forcedTrackIn(Language language) {
    return trackIn(forcedRenditions, language);
  }

  private Optional<SubtitleRendition> trackIn(
      List<SubtitleRendition> candidates, Language language) {
    return defaultFirst(candidates, tagged -> tagged == language)
        .or(() -> defaultFirst(candidates, tagged -> tagged.base() == language.base()));
  }

  private Optional<SubtitleRendition> defaultFirst(
      List<SubtitleRendition> candidates, Predicate<Language> matches) {
    var inLanguage =
        candidates.stream()
            .filter(rendition -> languageOf(rendition).filter(matches).isPresent())
            .toList();
    return inLanguage.stream()
        .filter(SubtitleRendition::isDefault)
        .findFirst()
        .or(() -> inLanguage.stream().findFirst());
  }

  private static Optional<Language> languageOf(SubtitleRendition rendition) {
    return rendition.languageTag().flatMap(Language::ofFileCode);
  }
}
