package com.streamarr.server.domain.subtitle;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.NonNull;

/** Which language tags name text that runs right to left. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class RightToLeftScripts {

  /**
   * Whether text in this BCP 47 language tag runs right to left. A script subtag decides when the
   * tag has one; otherwise the language's usual script does. Case does not matter.
   */
  public static boolean isRightToLeft(@NonNull String languageTag) {
    throw new UnsupportedOperationException("OpenCode implements this");
  }
}
