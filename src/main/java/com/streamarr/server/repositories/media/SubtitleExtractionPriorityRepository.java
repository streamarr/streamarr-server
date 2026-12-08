package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import java.util.UUID;

@FunctionalInterface
public interface SubtitleExtractionPriorityRepository {

  /**
   * Raises the claim priority of the file's scheduled subtitle extraction and keeps its execution
   * time, request and failure history. Returns {@code false} without writing when the file has no
   * scheduled extraction or its extraction already has at least that priority.
   */
  boolean tryRaisePriority(UUID mediaFileId, SubtitleExtractionPriority priority);
}
