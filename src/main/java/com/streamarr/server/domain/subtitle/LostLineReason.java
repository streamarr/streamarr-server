package com.streamarr.server.domain.subtitle;

/** Why an extracted track's WebVTT document lacks lines of the source track (ADR 0113). */
public enum LostLineReason {
  NOT_UTF8,
  ASS_DRAWING,
  OTHER
}
