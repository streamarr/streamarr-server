package com.streamarr.server.services.streaming;

/** Why an execution target refused to start a job attempt. */
public enum StartRefusal {
  NO_FREE_JOB_SLOT,
  INCOMPATIBLE,
  /** The start may have reached the worker. Every other refusal comes before the send. */
  SEND_FAILED
}
