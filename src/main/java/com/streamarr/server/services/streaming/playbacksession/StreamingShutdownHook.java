package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.UnservedSegments;
import jakarta.annotation.PreDestroy;
import java.util.Collection;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class StreamingShutdownHook {

  private final StreamingService streamingService;
  private final PlaybackSessionService playbackSessionService;
  private final UnservedSegments unservedSegments;

  @PreDestroy
  public void onShutdown() {
    unservedSegments.serverShutdownBegins();
    closePlaybackSessions();
    var sessions = streamingService.getAllSessions();
    if (sessions.isEmpty()) {
      return;
    }

    endStreamSessions(sessions);
  }

  private void closePlaybackSessions() {
    try {
      playbackSessionService.closeAll();
    } catch (RuntimeException failure) {
      log.warn("Failed to close logical playback sessions during shutdown", failure);
    }
  }

  private void endStreamSessions(Collection<StreamSession> sessions) {
    log.info("Shutting down {} active streaming session(s)", sessions.size());
    for (var session : List.copyOf(sessions)) {
      try {
        streamingService.endStreamSession(session.getRegistration());
      } catch (Exception ex) {
        log.warn("Failed to destroy session {} during shutdown", session.getStreamSessionId(), ex);
      }
    }
  }
}
