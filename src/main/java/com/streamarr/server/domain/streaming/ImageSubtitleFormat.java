package com.streamarr.server.domain.streaming;

import java.util.Arrays;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** A subtitle format that holds pictures, which never become a text rendition (ADR 0097). */
@RequiredArgsConstructor
public enum ImageSubtitleFormat {
  PGS("hdmv_pgs_subtitle"),
  VOBSUB("dvd_subtitle"),
  DVB("dvb_subtitle");

  private final String probedCodec;

  /** The format of the subtitle codec that the probe names; empty for any other codec. */
  public static Optional<ImageSubtitleFormat> ofProbedCodec(@NonNull String codec) {
    return Arrays.stream(values()).filter(format -> format.probedCodec.equals(codec)).findFirst();
  }
}
