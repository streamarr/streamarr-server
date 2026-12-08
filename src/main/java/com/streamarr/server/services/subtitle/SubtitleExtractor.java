package com.streamarr.server.services.subtitle;

import java.util.Optional;

/** Runs subtitle extraction attempts on workers (ADR 0113). */
public interface SubtitleExtractor {

  /** Whether a connected worker can take another subtitle extraction attempt now. */
  boolean hasFreeCapacity();

  /**
   * Runs the attempt and waits for its end. Empty when no worker took the attempt or the server
   * stopped it, which never counts as a failed attempt.
   */
  Optional<SubtitleExtractionAttemptEnd> extract(SubtitleExtractionAttempt attempt);
}
