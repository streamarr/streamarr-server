package com.streamarr.server.domain.subtitle;

/**
 * Why a whole subtitle extraction failed: what its last failed attempt reported, or that the
 * attempt ended without a report that the server accepted (ADR 0113).
 */
public enum SubtitleExtractionFailureReason {
  UNSUPPORTED_VERSION,
  INVALID_REQUEST,
  EXECUTION_FAILED,
  ENDED_WITHOUT_REPORT
}
