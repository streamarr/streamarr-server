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

  // The probe keeps no handler type, so a handler name that equals any type counts as generic. The
  // codes come from the MP4 Registration Authority's handler registry
  // (https://mp4ra.org/registered-types/handlers), Apple's QuickTime File Format documentation, the
  // QuickTime 7 headers of the Mac OS X 10.6 SDK (Movies.h, QuickTimeVR.h) and FFmpeg's MP4 muxer.
  // The name is compared stripped, so a code that ends in a space is stored without it.
  private static final Set<String> HANDLER_TYPES =
      Set.of(
          "3gsd", "auxv", "avmd", "clcp", "cpad", "crsm", "dmbd", "dtva", "dvmd", "fdsm", "gesm",
          "GRAP", "hint", "hpix", "ID32", "ipdc", "ipsm", "m7sm", "meta", "mjsm", "mp21", "mp7b",
          "mp7t", "mpd", "mpdl", "MPEG", "musi", "nrtm", "null", "ocsm", "odsm", "pict", "qd3d",
          "sbtl", "sdsm", "skmm", "smhr", "soun", "sprt", "strm", "subt", "text", "tmcd", "twen",
          "uri", "vide", "volv", "hapt", "nnet", "qtvr", "pano", "obje", "STpn", "stna", "gnrc",
          "flsh", "moov", "skin", "tc64", "qtz", "hndl", "ptr", "rsrc", "wire", "mhlr", "dhlr",
          "alis", "url", "subp", "mdir", "mdta");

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
