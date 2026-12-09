package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The full subtitle rendition that a stream session starts on (ADR 0096): the client's subtitle
 * language whatever the subtitle mode, then under ALWAYS the preference's subtitle languages and
 * the language of the file's default subtitle track. A language applies only with a full track.
 */
final class StartingSubtitleRendition {

  private StartingSubtitleRendition() {}

  static Optional<SubtitleRendition> chosenFrom(
      List<SubtitleRendition> renditions, StreamingOptions options, LanguagePreference preference) {
    var full = renditions.stream().filter(rendition -> !rendition.forced()).toList();
    var fromClient =
        Optional.ofNullable(options.subtitleLanguage())
            .flatMap(language -> fullTrackIn(full, language));
    if (fromClient.isPresent() || preference.subtitleMode() != SubtitlePreferenceMode.ALWAYS) {
      return fromClient;
    }

    return Stream.concat(
            preference.subtitleLanguages().stream(), fileDefaultLanguage(renditions).stream())
        .flatMap(language -> fullTrackIn(full, language).stream())
        .findFirst();
  }

  private static Optional<Language> fileDefaultLanguage(List<SubtitleRendition> renditions) {
    return renditions.stream()
        .filter(SubtitleRendition::isDefault)
        .findFirst()
        .flatMap(StartingSubtitleRendition::languageOf);
  }

  // A track in the language itself wins over one in its base language, as the audio match does.
  private static Optional<SubtitleRendition> fullTrackIn(
      List<SubtitleRendition> full, Language language) {
    return defaultFirst(full, tagged -> tagged == language)
        .or(() -> defaultFirst(full, tagged -> tagged.base() == language.base()));
  }

  private static Optional<SubtitleRendition> defaultFirst(
      List<SubtitleRendition> full, Predicate<Language> matches) {
    var inLanguage =
        full.stream()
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
