package com.streamarr.server.domain.subtitle;

import java.util.Locale;
import java.util.Set;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.NonNull;

/** Which language tags name text that runs right to left. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class RightToLeftScripts {

  private static final Set<String> RIGHT_TO_LEFT_SCRIPTS =
      Set.of("arab", "aran", "hebr", "thaa", "syrc", "nkoo", "adlm", "rohg");

  private static final Set<String> RIGHT_TO_LEFT_LANGUAGES =
      Set.of(
          "ar", "ara", "he", "heb", "iw", "fa", "fas", "per", "ur", "urd", "yi", "yid", "ji", "dv",
          "div", "ps", "pus", "ckb", "ug", "uig", "sd", "snd", "syr", "nqo", "ks", "kas");

  /**
   * Whether text in this BCP 47 language tag, or ISO 639 code, runs right to left. A script subtag
   * after the language decides when the tag has one; otherwise the language's usual script does.
   */
  public static boolean isRightToLeft(@NonNull String languageTag) {
    var locale = Locale.forLanguageTag(languageTag.replace('_', '-'));
    if (!locale.getScript().isEmpty()) {
      return RIGHT_TO_LEFT_SCRIPTS.contains(locale.getScript().toLowerCase(Locale.ROOT));
    }

    return RIGHT_TO_LEFT_LANGUAGES.contains(locale.getLanguage());
  }
}
