package com.streamarr.server.domain.subtitle;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.NonNull;

/** Which language tags name text that runs right to left. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class RightToLeftScripts {

  private static final Set<String> RIGHT_TO_LEFT_SCRIPTS =
      Set.of("arab", "hebr", "thaa", "syrc", "nkoo", "adlm");

  private static final Set<String> RIGHT_TO_LEFT_LANGUAGES =
      Set.of("ar", "he", "iw", "fa", "ur", "yi", "ji", "dv", "ps", "ckb", "ug", "sd", "syr", "nqo");

  /**
   * Whether text in this BCP 47 language tag runs right to left. A script subtag decides when the
   * tag has one; otherwise the language's usual script does. Case does not matter.
   */
  public static boolean isRightToLeft(@NonNull String languageTag) {
    var subtags = languageTag.toLowerCase(Locale.ROOT).split("[-_]");
    var script = scriptSubtagOf(subtags);
    if (script.isPresent()) {
      return RIGHT_TO_LEFT_SCRIPTS.contains(script.get());
    }

    return RIGHT_TO_LEFT_LANGUAGES.contains(subtags[0]);
  }

  private static Optional<String> scriptSubtagOf(String[] subtags) {
    return Arrays.stream(subtags, 1, subtags.length)
        .filter(RightToLeftScripts::isFourLetterScript)
        .findFirst();
  }

  private static boolean isFourLetterScript(String subtag) {
    return subtag.length() == 4 && subtag.chars().allMatch(Character::isLetter);
  }
}
