package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import lombok.NonNull;

/** What one subtitle extraction execution left for its completion to decide. */
public sealed interface SubtitleExtractionResult {

  /** Nothing is left to do for the request's snapshot: stored now, or moot. */
  record Completed() implements SubtitleExtractionResult {}

  /** The media file no longer matches its stored probe outcome, so nothing was stored. */
  record SourceChanged() implements SubtitleExtractionResult {}

  /**
   * The stored extraction already read the request's inputs. Its completion removes the execution
   * only while that extraction is still stored, and runs it again at once otherwise.
   */
  record AlreadyStored() implements SubtitleExtractionResult {}

  /** No worker took the attempt; it runs again after the busy retry delay and never counts. */
  record Deferred() implements SubtitleExtractionResult {}

  /**
   * The stored probe outcome changed during the attempt; it runs again at once and never counts.
   */
  record InputsChanged() implements SubtitleExtractionResult {}

  /** The attempt failed; {@code failure} is the extraction to store once attempts run out. */
  record Failed(@NonNull SubtitleExtraction failure) implements SubtitleExtractionResult {}
}
