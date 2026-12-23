package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A worker reports that a running job attempt advanced: its producer read more of FFmpeg's output,
 * its search for the video's last keyframe read more of the source, or its FFmpeg read more of the
 * source while its audio's input read on and FFmpeg wrote nothing (ADR 0037).
 */
@Builder
public record JobAttemptProgressedEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
