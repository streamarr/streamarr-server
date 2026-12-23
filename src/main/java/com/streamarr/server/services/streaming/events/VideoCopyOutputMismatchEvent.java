package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.NonNull;

public record VideoCopyOutputMismatchEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
