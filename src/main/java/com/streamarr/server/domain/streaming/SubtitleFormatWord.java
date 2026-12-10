package com.streamarr.server.domain.streaming;

import java.util.Optional;

/** The plain words for a subtitle track's source format, which end its name (ADR 0114). */
final class SubtitleFormatWord {

  private SubtitleFormatWord() {}

  static Optional<String> of(StreamInfo stream) {
    return stream.codec().flatMap(SubtitleFormatWord::word);
  }

  private static Optional<String> word(String codec) {
    return switch (codec) {
      case "subrip" -> Optional.of("SRT");
      case "ass" -> Optional.of("ASS");
      case "ssa" -> Optional.of("SSA");
      case "webvtt" -> Optional.of("WebVTT");
      case "mov_text" -> Optional.of("MP4 Text");
      case "hdmv_pgs_subtitle" -> Optional.of("PGS");
      case "dvd_subtitle" -> Optional.of("VobSub");
      case "dvb_subtitle" -> Optional.of("DVB");
      case "eia_608" -> Optional.of("CEA-608");
      default -> Optional.empty();
    };
  }
}
