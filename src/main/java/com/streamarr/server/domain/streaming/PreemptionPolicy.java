package com.streamarr.server.domain.streaming;

/** What a full worker may stop to run a job attempt (ADR 0089). */
public enum PreemptionPolicy {
  /** The worker stops nothing, and refuses the start. */
  NEVER,
  /** The worker may stop a left variant. */
  LEFT_VARIANT
}
