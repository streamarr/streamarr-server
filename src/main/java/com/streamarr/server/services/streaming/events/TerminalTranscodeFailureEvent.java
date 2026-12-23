package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A job attempt failed in a way that a replacement attempt would repeat, and no other format
 * attempt follows it. A copy's output mismatch publishes {@link VideoCopyOutputMismatchEvent}
 * instead, because every playback choice falls back to an encode.
 */
@Builder
public record TerminalTranscodeFailureEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel,
    @NonNull TranscodeFailure failure) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
