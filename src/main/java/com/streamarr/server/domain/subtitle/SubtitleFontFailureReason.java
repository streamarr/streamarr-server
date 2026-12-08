package com.streamarr.server.domain.subtitle;

/** Why a font of the media file failed. A font fails alone (ADR 0112). */
public enum SubtitleFontFailureReason {
  TOO_LARGE,
  UNREADABLE
}
