package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import lombok.NonNull;

public sealed interface PlaybackFormatAttempt {
  StreamSessionRegistration registration();

  default UUID streamSessionId() {
    return registration().streamSessionId();
  }

  record Pending(@NonNull StreamSessionRegistration registration)
      implements PlaybackFormatAttempt {}

  record Ready(@NonNull StreamSession session) implements PlaybackFormatAttempt {
    @Override
    public StreamSessionRegistration registration() {
      return session.getRegistration();
    }
  }

  record Failed(
      @NonNull StreamSessionRegistration registration, @NonNull PlaybackSessionFailure reason)
      implements PlaybackFormatAttempt {}
}
