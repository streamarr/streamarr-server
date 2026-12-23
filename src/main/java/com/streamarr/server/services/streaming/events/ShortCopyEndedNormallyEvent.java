package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.NonNull;

/** The first short copy established where every source stream has ended (ADR 0107). */
public record ShortCopyEndedNormallyEvent(@NonNull StreamSessionRegistration registration) {
  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
