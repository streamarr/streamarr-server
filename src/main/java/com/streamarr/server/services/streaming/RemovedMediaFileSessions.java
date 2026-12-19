package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class RemovedMediaFileSessions {

  private final StreamingService streamingService;
  private final PlaybackSessionService playbackSessionService;

  /** Ends this server instance's playback sessions and stream sessions that play these files. */
  public void end(Set<UUID> mediaFileIds) {
    try {
      if (mediaFileIds.isEmpty()) {
        return;
      }

      closePlaybackSessions(mediaFileIds);
      streamingService.getAllSessions().stream()
          .filter(session -> mediaFileIds.contains(session.getMediaFileId()))
          .map(StreamSession::getSessionId)
          .forEach(streamingService::destroySession);
    } catch (Exception e) {
      log.warn("Failed to terminate streaming sessions: {}", e.getMessage());
    }
  }

  private void closePlaybackSessions(Set<UUID> mediaFileIds) {
    try {
      playbackSessionService.closeMediaFiles(mediaFileIds);
    } catch (RuntimeException failure) {
      log.warn("Failed to close logical playback sessions for removed media", failure);
    }
  }
}
