package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.MediaProbe;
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

  private final List<SubtitleRendition> fullRenditions;
  private final Optional<Language> fileDefaultLanguage;

  StartingSubtitleRendition(List<SubtitleRendition> renditions, MediaProbe probe) {
    fullRenditions = renditions.stream().filter(rendition -> !rendition.forced()).toList();
    fileDefaultLanguage = probe.defaultSubtitleLanguage();
  }

  Optional<SubtitleRendition> chosenFor(StreamingOptions options, LanguagePreference preference) {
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
    return defaultFirst(tagged -> tagged == language)
        .or(() -> defaultFirst(tagged -> tagged.base() == language.base()));
  }

  private Optional<SubtitleRendition> defaultFirst(Predicate<Language> matches) {
    var inLanguage =
        fullRenditions.stream()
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
