package com.streamarr.server.services.streaming.remote;

import com.streamarr.transcode.v1.VariantJob;

/** How a worker's report that a job attempt ended matched the server's state. */
sealed interface ReportedJobAttemptEnd {
  /** The worker's session ran the job attempt, which the report ends. */
  record Released(VariantJob job) implements ReportedJobAttemptEnd {}

  /** The server had stopped the job attempt and was waiting for the worker to report its end. */
  record StoppedByServer() implements ReportedJobAttemptEnd {}

  /** The worker's current session neither ran the job attempt nor was told to stop it. */
  record Unknown() implements ReportedJobAttemptEnd {}
}
