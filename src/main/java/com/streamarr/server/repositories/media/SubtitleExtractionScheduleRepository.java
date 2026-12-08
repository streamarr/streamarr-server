package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;

@FunctionalInterface
public interface SubtitleExtractionScheduleRepository {

  /**
   * Schedules the file's extraction in the caller's transaction unless one is already scheduled. A
   * schedule that another transaction has not committed yet is waited for and then kept.
   */
  void scheduleIfAbsent(SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority);
}
