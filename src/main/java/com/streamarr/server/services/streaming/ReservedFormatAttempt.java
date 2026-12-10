package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The format attempt a reservation starts: its stream session and the video operations it may use.
 * It plays {@code choice}, or {@code choiceWhenEncoding} once it turns out to encode.
 */
@Builder
record ReservedFormatAttempt(
    @NonNull UUID streamId,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull PlayingChoice choice,
    @NonNull PlayingChoice choiceWhenEncoding,
    @NonNull Optional<String> softwareEncodeCodecFamily,
    boolean spendsAFormatAttempt) {

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  static class ReservedFormatAttemptBuilder {
    private Optional<String> softwareEncodeCodecFamily = Optional.empty();
    private boolean spendsAFormatAttempt = true;
  }
}
