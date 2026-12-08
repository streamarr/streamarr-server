package com.streamarr.server.domain.subtitle;

/** Why one track of a subtitle extraction failed. One track's failure never fails another. */
public enum SubtitleTrackFailureReason {
  SOURCE_UNAVAILABLE,
  NOT_A_SUBTITLE_STREAM,
  IMAGE_SUBTITLE_CODEC,
  UNSUPPORTED_CODEC,
  EXTRACTION_FAILED,
  DOCUMENT_TOO_LARGE
}
