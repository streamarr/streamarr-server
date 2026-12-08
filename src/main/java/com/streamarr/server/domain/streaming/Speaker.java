package com.streamarr.server.domain.streaming;

import java.util.Optional;

/** A channel of an audio layout, under FFmpeg's name for it. */
enum Speaker {
  FL,
  FR,
  FC,
  LFE,
  BL,
  BR,
  FLC,
  FRC,
  BC,
  SL,
  SR,
  TC,
  TFL,
  TFC,
  TFR,
  TBL,
  TBC,
  TBR,
  DL,
  DR,
  WL,
  WR,
  SDL,
  SDR,
  LFE2,
  TSL,
  TSR,
  BFC,
  BFL,
  BFR,
  SSL,
  SSR,
  TTL,
  TTR,
  BIL,
  BIR;

  /**
   * The speaker in the other position of the same surround pair: a side pair and a back pair are
   * one surround pair (ADR 0105).
   */
  Optional<Speaker> surroundPartner() {
    return switch (this) {
      case SL -> Optional.of(BL);
      case SR -> Optional.of(BR);
      case BL -> Optional.of(SL);
      case BR -> Optional.of(SR);
      default -> Optional.empty();
    };
  }
}
