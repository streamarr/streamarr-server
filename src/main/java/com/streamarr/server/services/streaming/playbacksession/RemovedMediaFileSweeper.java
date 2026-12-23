package com.streamarr.server.services.streaming.playbacksession;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Ends this server instance's sessions whose media files no longer exist on the reaper's interval,
 * so a removal whose LibraryRemoved message never arrived, or whose check failed, still ends them.
 */
@Component
@ConditionalOnProperty(
    name = "streaming.removed-media-file-sweep.enabled",
    havingValue = "true",
    matchIfMissing = true)
@RequiredArgsConstructor
class RemovedMediaFileSweeper {

  private final RemovedMediaFileSessions removedMediaFileSessions;

  @Scheduled(fixedDelayString = "${streaming.reaper-interval-ms:15000}")
  void sweep() {
    removedMediaFileSessions.endWhereMediaFilesNoLongerExist();
  }
}
