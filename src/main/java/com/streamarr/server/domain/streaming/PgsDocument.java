package com.streamarr.server.domain.streaming;

/**
 * The SUP document a subtitle extraction kept for a media file's PGS track, in the attempt's folder
 * (issue #506). The track has no WebVTT rendition.
 */
public record PgsDocument(int trackNumber) {}
