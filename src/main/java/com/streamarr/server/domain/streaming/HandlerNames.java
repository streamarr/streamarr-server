package com.streamarr.server.domain.streaming;

import java.util.Set;
import lombok.NonNull;

/** The server's rule for MP4 handler names that name only a track's type (ADR 0043). */
final class HandlerNames {

  // The first four are MediaInfo's localized prefixes. Apple's capture and export write "Core Media
  // Audio", and YouTube's MP4 files carry "ISO Media file produced by Google Inc.".
  private static final Set<String> GENERIC_PREFIXES =
      Set.of(
          "Gestionnaire ",
          "Module ",
          "Gestor ",
          "Procedura ",
          "Core Media ",
          "ISO Media file produced by");

  // The ISO base media and QuickTime handler types. The probe stores no handler type, so a name
  // that equals one counts as generic.
  private static final Set<String> HANDLER_TYPES =
      Set.of(
          "soun", "vide", "sbtl", "text", "subt", "subp", "clcp", "hint", "tmcd", "meta", "data",
          "pict", "auxv", "mdir", "mdta", "odsm", "sdsm");

  private HandlerNames() {}

  /** Whether a muxer wrote the handler name for the track's type rather than for the track. */
  static boolean isGeneric(@NonNull String handlerName) {
    if (handlerName.contains("Handler") || handlerName.contains(" handler")) {
      return true;
    }

    return startsWithGenericPrefix(handlerName) || HANDLER_TYPES.contains(handlerName);
  }

  private static boolean startsWithGenericPrefix(String handlerName) {
    return GENERIC_PREFIXES.stream().anyMatch(handlerName::startsWith);
  }
}
