package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.task.BitrateScanPriority;
import java.util.UUID;

@FunctionalInterface
public interface BitrateScanPriorityRepository {

  /**
   * Raises the file's bitrate scan priority, which a running scan keeps for its remaining chunks.
   * False without writing when there is no scan or it already has at least that priority.
   */
  boolean tryRaisePriority(UUID mediaFileId, BitrateScanPriority priority);
}
