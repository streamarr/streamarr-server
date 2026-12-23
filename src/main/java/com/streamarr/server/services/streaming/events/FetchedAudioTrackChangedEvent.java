package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.NonNull;

/**
 * The client fetched a media segment of the audio track at {@code streamIndex}: its stream
 * session's first fetch the server tracks, or one of another track than the fetch before it (ADR
 * 0043).
 */
public record FetchedAudioTrackChangedEvent(
    @NonNull StreamSessionRegistration registration, int streamIndex) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
