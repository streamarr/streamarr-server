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

  // Every code in the MP4 Registration Authority's handler registry
  // (https://mp4ra.org/registered-types/handlers), QuickTime's handler component types and alias
  // data handler, and the types FFmpeg's MP4 muxer writes that neither lists. The probe stores no
  // handler type, so a name that equals one counts as generic. The name is compared stripped, so
  // "mpd ", "uri " and "url " are stored without their end space.
  private static final Set<String> HANDLER_TYPES =
      Set.of(
          "3gsd", "auxv", "avmd", "clcp", "cpad", "crsm", "dmbd", "dtva", "dvmd", "fdsm", "gesm",
          "GRAP", "hint", "hpix", "ID32", "ipdc", "ipsm", "m7sm", "meta", "mjsm", "mp21", "mp7b",
          "mp7t", "mpd", "mpdl", "MPEG", "musi", "nrtm", "null", "ocsm", "odsm", "pict", "qd3d",
          "sbtl", "sdsm", "skmm", "smhr", "soun", "sprt", "strm", "subt", "text", "tmcd", "twen",
          "uri", "vide", "volv", "hapt", "nnet", "mhlr", "dhlr", "alis", "url", "subp", "mdir",
          "mdta");

  private HandlerNames() {}

  /** Whether a muxer wrote the handler name for the track's type rather than for the track. */
  static boolean isGeneric(@NonNull String handlerName) {
    if (handlerName.contains("Handler") || handlerName.contains(" handler")) {
      return true;
    }

    return startsWithGenericPrefix(handlerName) || HANDLER_TYPES.contains(handlerName.strip());
  }

  private static boolean startsWithGenericPrefix(String handlerName) {
    return GENERIC_PREFIXES.stream().anyMatch(handlerName::startsWith);
  }
}
