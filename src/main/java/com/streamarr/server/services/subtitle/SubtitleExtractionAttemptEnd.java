package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import lombok.NonNull;

/** How a subtitle extraction attempt that a worker took ended. */
public sealed interface SubtitleExtractionAttemptEnd {

  /**
   * The worker's accepted report, after the attempt's files were written. The server fails an
   * invalid request itself, as the worker would, without sending it.
   */
  record Reported(@NonNull SubtitleExtractionOutcome outcome)
      implements SubtitleExtractionAttemptEnd {}

  /**
   * The attempt ended without a report that the server accepted, as when it reached the server's
   * timeout.
   */
  record EndedWithoutReport() implements SubtitleExtractionAttemptEnd {}
}
