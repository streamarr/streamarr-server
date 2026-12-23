package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.NonNull;

/**
 * A profile 7 to 8.1 copy failed on a picture whose RPU the worker cannot convert, which every
 * attempt of the copy repeats (#651); the playback session moves to the copy with Dolby Vision
 * stripped (ADR 0052).
 */
public record DolbyVisionConversionFailedEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
