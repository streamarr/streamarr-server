package com.streamarr.server.services.streaming;

/** Why an execution target refused to start a job attempt. */
public enum StartRefusal {
  NO_FREE_JOB_SLOT,
  INCOMPATIBLE,
  SEND_FAILED
}
