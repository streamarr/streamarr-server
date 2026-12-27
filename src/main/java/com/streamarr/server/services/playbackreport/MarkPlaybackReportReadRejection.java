package com.streamarr.server.services.playbackreport;

/** Why the server marked no playback report read. */
public sealed interface MarkPlaybackReportReadRejection {

  /** No report has the ID, or the server deleted it since. */
  record PlaybackReportMissing() implements MarkPlaybackReportReadRejection {}
}
