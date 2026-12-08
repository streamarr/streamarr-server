package com.streamarr.server.services.streaming.remote;

/** Whether the server admits a report call of a subtitle extraction attempt. */
sealed interface SubtitleReportAdmission {

  record Admitted(SubtitleExtractionAttempts.ReportedAttempt attempt)
      implements SubtitleReportAdmission {}

  /** The call names no attempt that the worker's live session runs. */
  record NotOwned() implements SubtitleReportAdmission {}

  /** Another report call of the attempt is open. */
  record AlreadyReported() implements SubtitleReportAdmission {}

  /** The server has cancelled the attempt, which waits for its worker's end. */
  record Cancelled() implements SubtitleReportAdmission {}
}
