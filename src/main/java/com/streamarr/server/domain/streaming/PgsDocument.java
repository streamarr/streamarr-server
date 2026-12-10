package com.streamarr.server.domain.streaming;

/**
 * The SUP document a subtitle extraction kept for a media file's PGS track, in the attempt's folder
 * (issue #506). The track has no WebVTT rendition. {@code position} counts among the media file's
 * subtitle tracks of every format, as a rendition's does (ADR 0097).
 */
public record PgsDocument(int trackNumber, int position) {}
