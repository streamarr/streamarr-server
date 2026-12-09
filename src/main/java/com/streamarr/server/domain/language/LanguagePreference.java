package com.streamarr.server.domain.language;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import lombok.Builder;
import lombok.NonNull;

/**
 * The language lists run from the title's override through the season's and the series' to the
 * Profile's, each language once (ADR 0096). The mode once the viewer turns subtitles off is OFF
 * when the levels wider than the title give OFF, else FORCED.
 */
@Builder
public record LanguagePreference(
    @NonNull List<Language> audioLanguages,
    @NonNull Optional<Language> subtitleLanguage,
    @NonNull List<Language> subtitleLanguages,
    @NonNull SubtitlePreferenceMode subtitleMode,
    @NonNull SubtitlePreferenceMode subtitleModeAfterOff,
    @NonNull PreferenceSource audioSource,
    @NonNull PreferenceSource subtitleSource) {

  public LanguagePreference {
    audioLanguages = List.copyOf(audioLanguages);
    subtitleLanguages = List.copyOf(subtitleLanguages);
  }

  /**
   * The preference that applies to a title of the lineage, from the Profile's overrides keyed by
   * title id and the Profile's own preferences.
   */
  public static LanguagePreference of(
      @NonNull TitleLineage lineage,
      @NonNull Map<UUID, LanguageOverride> overrides,
      @NonNull ProfileLanguagePreferences profile) {
    var scoped =
        lineage.scopes().stream()
            .filter(scope -> overrides.containsKey(scope.titleId()))
            .map(scope -> new ScopedOverride(scope.kind().source(), overrides.get(scope.titleId())))
            .toList();

    return LanguagePreference.builder()
        .audioLanguages(inOrder(scoped, LanguageOverride::audioLanguage, profile.audioLanguages()))
        .audioSource(firstSourceWhere(scoped, override -> override.audioLanguage().isPresent()))
        .subtitleLanguage(
            firstSet(scoped, LanguageOverride::subtitleLanguage).or(profile::subtitleLanguage))
        .subtitleLanguages(
            inOrder(
                scoped,
                LanguageOverride::subtitleLanguage,
                profile.subtitleLanguage().stream().toList()))
        .subtitleMode(
            firstSet(scoped, LanguageOverride::subtitleMode).orElse(profile.subtitleMode()))
        .subtitleModeAfterOff(subtitleModeAfterOff(scoped, profile))
        .subtitleSource(firstSourceWhere(scoped, LanguageOverride::setsSubtitles))
        .build();
  }

  private static SubtitlePreferenceMode subtitleModeAfterOff(
      List<ScopedOverride> scoped, ProfileLanguagePreferences profile) {
    var wider = scoped.stream().filter(entry -> entry.source() != PreferenceSource.TITLE).toList();
    var widerMode = firstSet(wider, LanguageOverride::subtitleMode).orElse(profile.subtitleMode());
    if (widerMode == SubtitlePreferenceMode.OFF) {
      return SubtitlePreferenceMode.OFF;
    }

    return SubtitlePreferenceMode.FORCED;
  }

  private record ScopedOverride(PreferenceSource source, LanguageOverride override) {}

  private static List<Language> inOrder(
      List<ScopedOverride> scoped,
      Function<LanguageOverride, Optional<Language>> field,
      List<Language> profileLanguages) {
    var languages = new LinkedHashSet<Language>();
    scoped.forEach(entry -> field.apply(entry.override()).ifPresent(languages::add));
    languages.addAll(profileLanguages);
    return List.copyOf(languages);
  }

  private static <T> Optional<T> firstSet(
      List<ScopedOverride> scoped, Function<LanguageOverride, Optional<T>> field) {
    return scoped.stream()
        .map(entry -> field.apply(entry.override()))
        .flatMap(Optional::stream)
        .findFirst();
  }

  private static PreferenceSource firstSourceWhere(
      List<ScopedOverride> scoped, Predicate<LanguageOverride> sets) {
    return scoped.stream()
        .filter(entry -> sets.test(entry.override()))
        .map(ScopedOverride::source)
        .findFirst()
        .orElse(PreferenceSource.PROFILE);
  }
}
