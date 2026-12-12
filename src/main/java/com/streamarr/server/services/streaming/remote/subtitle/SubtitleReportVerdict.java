package com.streamarr.server.services.streaming.remote.subtitle;

import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import java.util.Optional;

/** What the server makes of the result of a subtitle extraction report. */
sealed interface SubtitleReportVerdict {

  /**
   * The attempt's end that the report states. Empty when the worker had no free unit, which leaves
   * the attempt untaken.
   */
  record Kept(Optional<SubtitleExtractionAttemptEnd> end) implements SubtitleReportVerdict {}

  record Broken(String rule) implements SubtitleReportVerdict {}
}
