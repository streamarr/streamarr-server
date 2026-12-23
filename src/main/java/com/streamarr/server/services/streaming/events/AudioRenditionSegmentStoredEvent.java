package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A job attempt's upload stored a segment of one of the stream session's audio renditions, under
 * the rendition's stream index and the segment's own name; {@code startSequenceNumber} is the index
 * the job attempt started at. An attempt that stores a segment again still announces it.
 */
@Builder
public record AudioRenditionSegmentStoredEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    int startSequenceNumber,
    int streamIndex,
    @NonNull String segmentName) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
