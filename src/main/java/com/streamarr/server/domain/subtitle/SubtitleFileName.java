package com.streamarr.server.domain.subtitle;

import com.streamarr.server.domain.language.Language;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the name of a subtitle file beside a media file says about its track (ADR 0097). The
 * language is a code, as the name writes it, or the English name of a language in the language
 * table or in Java's locale data.
 */
@Builder
public record SubtitleFileName(
    @NonNull Optional<String> language,
    @NonNull Optional<String> title,
    boolean isForced,
    boolean isDefault,
    boolean hearingImpaired) {

  private static final Map<String, String> CODECS_BY_EXTENSION =
      Map.of("srt", "subrip", "ass", "ass", "ssa", "ssa", "vtt", "webvtt");
  private static final String FORCED_TOKEN = "forced";
  private static final String DEFAULT_TOKEN = "default";
  private static final Set<String> HEARING_IMPAIRED_TOKENS = Set.of("sdh", "cc", "hi");
  private static final Set<String> FLAG_TOKENS =
      Set.of(FORCED_TOKEN, DEFAULT_TOKEN, "sdh", "cc", "hi");

  private static final Pattern LANGUAGE_TAG =
      Pattern.compile(
          "(?<language>\\p{Alpha}{2,3})(?:[-_](?<script>\\p{Alpha}{4}))?"
              + "(?:[-_](?<region>\\p{Alpha}{2}|\\p{Digit}{3}))?");
  private static final Set<String> REGIONS = Set.of(Locale.getISOCountries());

  // Java's locale data leaves out rare ISO 639 languages whose codes are English words, such as
  // "alt" and "new".
  private static final Set<String> LOCALE_DATA_LANGUAGES =
      Arrays.stream(Locale.getAvailableLocales())
          .map(Locale::getLanguage)
          .filter(Predicate.not(String::isEmpty))
          .collect(Collectors.toUnmodifiableSet());

  private static final Set<String> LOCALE_DATA_SCRIPTS =
      Arrays.stream(Locale.getAvailableLocales())
          .map(locale -> lowerCase(locale.getScript()))
          .filter(Predicate.not(String::isEmpty))
          .collect(Collectors.toUnmodifiableSet());

  private static final Map<String, String> TAGS_BY_ENGLISH_NAME =
      Stream.concat(
              Arrays.stream(Language.values())
                  .filter(language -> language.base() == language)
                  .map(Language::tag),
              LOCALE_DATA_LANGUAGES.stream().sorted())
          .collect(
              Collectors.toUnmodifiableMap(
                  tag -> lowerCase(Locale.of(tag).getDisplayLanguage(Locale.ENGLISH)),
                  Function.identity(),
                  (first, _) -> first));

  // Lombok skips its own builder() because this one exists.
  public static SubtitleFileNameBuilder builder() {
    return new SubtitleFileNameBuilder().language(Optional.empty()).title(Optional.empty());
  }

  /** Whether the file name ends in the extension of a SubRip, ASS, SSA or WebVTT file. */
  public static boolean isSubtitleFileName(@NonNull String fileName) {
    return codecOf(fileName).isPresent();
  }

  /** The FFmpeg codec of a SubRip, ASS, SSA or WebVTT file, which its extension names. */
  public static Optional<String> codecOf(@NonNull String fileName) {
    var dot = fileName.lastIndexOf('.');
    if (dot <= 0) {
      return Optional.empty();
    }

    return Optional.ofNullable(CODECS_BY_EXTENSION.get(lowerCase(fileName.substring(dot + 1))));
  }

  /**
   * What the subtitle file's name says, when the name is the media file's base name, then any
   * dot-separated tokens, then a subtitle extension, in any letter case. Empty otherwise.
   */
  public static Optional<SubtitleFileName> belongingTo(
      @NonNull String mediaFileName, @NonNull String subtitleFileName) {
    var baseName = baseNameOf(mediaFileName);
    if (!isSubtitleFileName(subtitleFileName)
        || !subtitleFileName.regionMatches(true, 0, baseName + ".", 0, baseName.length() + 1)) {
      return Optional.empty();
    }

    var tokens =
        subtitleFileName
            .substring(baseName.length(), subtitleFileName.lastIndexOf('.'))
            .split("\\.");
    return Optional.of(read(Arrays.stream(tokens).filter(Predicate.not(String::isBlank)).toList()));
  }

  private static SubtitleFileName read(List<String> tokens) {
    var lowerCaseTokens =
        tokens.stream().map(SubtitleFileName::lowerCase).collect(Collectors.toUnmodifiableSet());
    var words = tokens.stream().filter(token -> !FLAG_TOKENS.contains(lowerCase(token))).toList();
    var titleWords = words.stream().filter(word -> languageOf(word).isEmpty()).toList();
    return builder()
        .language(
            words.stream().map(SubtitleFileName::languageOf).flatMap(Optional::stream).findFirst())
        .title(Optional.of(String.join(" ", titleWords)).filter(Predicate.not(String::isEmpty)))
        .isForced(lowerCaseTokens.contains(FORCED_TOKEN))
        .isDefault(lowerCaseTokens.contains(DEFAULT_TOKEN))
        .hearingImpaired(!Collections.disjoint(lowerCaseTokens, HEARING_IMPAIRED_TOKENS))
        .build();
  }

  private static Optional<String> languageOf(String word) {
    if (isLanguageCode(word)) {
      return Optional.of(word);
    }

    return Optional.ofNullable(TAGS_BY_ENGLISH_NAME.get(lowerCase(word)));
  }

  // A subtag that names no script or region, as in "in-full", makes the token a title word.
  private static boolean isLanguageCode(String word) {
    var tag = LANGUAGE_TAG.matcher(word);
    if (!tag.matches()) {
      return false;
    }

    return namesLanguage(tag.group("language"))
        && namesScript(tag.group("script"))
        && namesRegion(tag.group("region"));
  }

  private static boolean namesLanguage(String subtag) {
    return Language.ofFileCode(subtag).isPresent()
        || LOCALE_DATA_LANGUAGES.contains(lowerCase(subtag));
  }

  // Java's locale data writes Chinese, Japanese and Korean in scripts that are no Unicode script,
  // such as Hant and Jpan.
  private static boolean namesScript(String subtag) {
    if (subtag == null || LOCALE_DATA_SCRIPTS.contains(lowerCase(subtag))) {
      return true;
    }

    try {
      Character.UnicodeScript.forName(subtag);
      return true;
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  private static boolean namesRegion(String subtag) {
    return subtag == null
        || REGIONS.contains(subtag.toUpperCase(Locale.ROOT))
        || Character.isDigit(subtag.charAt(0));
  }

  private static String baseNameOf(String fileName) {
    var dot = fileName.lastIndexOf('.');
    if (dot <= 0) {
      return fileName;
    }

    return fileName.substring(0, dot);
  }

  private static String lowerCase(String value) {
    return value.toLowerCase(Locale.ROOT);
  }
}
