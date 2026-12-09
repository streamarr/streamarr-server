package com.streamarr.server.domain.streaming;

import java.util.Arrays;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** A subtitle format that holds pictures, which never become a text rendition (ADR 0097). */
@RequiredArgsConstructor
public enum ImageSubtitleFormat {
  PGS("hdmv_pgs_subtitle", VideoEncodeFeature.BURN_IN_PGS),
  VOBSUB("dvd_subtitle", VideoEncodeFeature.BURN_IN_VOBSUB),
  DVB("dvb_subtitle", VideoEncodeFeature.BURN_IN_DVB);

  private final String probedCodec;
  private final VideoEncodeFeature burnInFeature;

  /** The format of the subtitle codec that the probe names; empty for any other codec. */
  public static Optional<ImageSubtitleFormat> ofProbedCodec(@NonNull String codec) {
    return Arrays.stream(values()).filter(format -> format.probedCodec.equals(codec)).findFirst();
  }

  /** What an encode that burns in a subtitle of this format needs from a worker's encoder. */
  public VideoEncodeFeature burnInFeature() {
    return burnInFeature;
  }
}
