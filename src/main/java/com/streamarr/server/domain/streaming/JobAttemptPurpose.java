package com.streamarr.server.domain.streaming;

/** What a job attempt runs for its player (ADR 0137). */
public enum JobAttemptPurpose {
  /** A variant that the player needs, other than the left variant. */
  NEEDED_VARIANT,
  /** The variant that the player leaves, until it has received a segment of its new variant. */
  LEFT_VARIANT
}
