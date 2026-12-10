package com.streamarr.server.domain.subtitle;

/**
 * The format of a track's original document (ADR 0112): SubRip for a SubRip track, ASS for an ASS
 * or SSA track, and a PGS track's SUP document for a PGS track. A WebVTT or mov_text track has no
 * original document.
 */
public enum OriginalDocumentFormat {
  SUBRIP,
  ASS,
  PGS
}
