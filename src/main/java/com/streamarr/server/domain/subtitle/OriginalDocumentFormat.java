package com.streamarr.server.domain.subtitle;

/**
 * The format of a track's original document (ADR 0112): SubRip for a SubRip track, ASS for an ASS
 * or SSA track. A WebVTT or mov_text track has no original document.
 */
public enum OriginalDocumentFormat {
  SUBRIP,
  ASS
}
