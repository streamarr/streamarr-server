package com.streamarr.server.domain.streaming;

import java.util.UUID;
import lombok.NonNull;

/**
 * One start of a stream session on this server instance (ADR 0129). A stream session that starts
 * again keeps its identifier, which the player's stream URLs name, and gets a new registration.
 */
public record StreamSessionRegistration(@NonNull UUID streamSessionId, @NonNull UUID id) {

  public StreamSessionRegistration {
    if (id.equals(streamSessionId)) {
      throw new IllegalArgumentException(
          "A registration needs an identifier other than that of its stream session " + id);
    }
  }

  /** The registration of the first start of a new stream session. */
  public static StreamSessionRegistration forNewStreamSession() {
    return forStartOf(UUID.randomUUID());
  }

  /** The registration of a new start, which no other start of the stream session shares. */
  public static StreamSessionRegistration forStartOf(@NonNull UUID streamSessionId) {
    return new StreamSessionRegistration(streamSessionId, UUID.randomUUID());
  }

  @Override
  public String toString() {
    return "%s (registration %s)".formatted(streamSessionId, id);
  }
}
