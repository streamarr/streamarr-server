package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.StreamingService;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@Builder
public class RemovedMediaFileSessions {

  private final StreamingService streamingService;
  private final PlaybackSessionService playbackSessionService;
  private final MediaFileRepository mediaFileRepository;
  private final ContainedFailureMetrics containedFailures;

  /** Ends this server instance's playback sessions and stream sessions that play these files. */
  public void end(Set<UUID> mediaFileIds) {
    try {
      if (mediaFileIds.isEmpty()) {
        return;
      }

      closePlaybackSessions(mediaFileIds);
      streamingService.getAllSessions().stream()
          .filter(session -> mediaFileIds.contains(session.getMediaFileId()))
          .map(StreamSession::getRegistration)
          .forEach(streamingService::endStreamSession);
    } catch (Exception e) {
      log.warn("Failed to terminate streaming sessions: {}", e.getMessage());
    }
  }

  /**
   * Ends this server instance's sessions whose media files no longer exist. It reads nothing when
   * this instance holds no session. A failed read ends no session; the next call reads again.
   */
  public void endWhereMediaFilesNoLongerExist() {
    try {
      end(missingMediaFilesPlayingHere());
    } catch (RuntimeException failure) {
      log.warn("Failed to find the sessions of media files that no longer exist", failure);
    }
  }

  private Set<UUID> missingMediaFilesPlayingHere() {
    var playing = new HashSet<UUID>();
    playbackSessionService.activity().stream()
        .map(PlaybackSessionActivity::mediaFileId)
        .forEach(playing::add);
    streamingService.getAllSessions().stream()
        .map(StreamSession::getMediaFileId)
        .forEach(playing::add);
    if (playing.isEmpty()) {
      return playing;
    }

    storedMediaFiles(playing).stream().map(MediaFile::getId).forEach(playing::remove);
    return playing;
  }

  private List<MediaFile> storedMediaFiles(Set<UUID> mediaFileIds) {
    try {
      return mediaFileRepository.findAllById(mediaFileIds);
    } catch (RuntimeException failure) {
      containedFailures.countRemovedMediaFileReadFailure();
      throw failure;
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
