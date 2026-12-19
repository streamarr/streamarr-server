package com.streamarr.server.domain.task;

import java.util.Optional;
import lombok.NonNull;

/**
 * The failed attempts of a scheduled subtitle extraction that read the inputs of {@code
 * failedInputsDigest}; busy workers, stops and changed inputs never count.
 */
public record SubtitleExtractionFailures(
    int failedAttempts, @NonNull Optional<String> failedInputsDigest) {

  public static final SubtitleExtractionFailures NONE =
      new SubtitleExtractionFailures(0, Optional.empty());
}
