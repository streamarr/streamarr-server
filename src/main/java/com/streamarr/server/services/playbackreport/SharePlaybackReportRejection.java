package com.streamarr.server.services.playbackreport;

import lombok.NonNull;

/** Why the server stored no playback report. */
public sealed interface SharePlaybackReportRejection {

  /**
   * The viewer owns no open playback session with that ID, or it started no format attempt on the
   * captured stream session. Another viewer's playback session reads as missing.
   */
  record PlaybackSessionMissing() implements SharePlaybackReportRejection {}

  record NoteTooLong(int maximumLength) implements SharePlaybackReportRejection {}

  record PlayerFigureInvalid(@NonNull PlayerFigure figure)
      implements SharePlaybackReportRejection {}
}
