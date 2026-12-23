package com.streamarr.server.services.streaming;

/** Why an execution target refused to start a job attempt. */
public enum StartRefusal {
  NO_FREE_JOB_SLOT,
  INCOMPATIBLE,
  /** The job attempt already has a worker. */
  ALREADY_ASSIGNED,
  /** The worker may have received the start. Every other refusal comes before the send. */
  SEND_FAILED
}
