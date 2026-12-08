package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import org.springframework.stereotype.Repository;

@Repository
public class JooqSubtitleExtractionScheduleRepository
    implements SubtitleExtractionScheduleRepository {

  @Override
  public void scheduleIfAbsent(
      SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {
    throw new UnsupportedOperationException("Not yet implemented");
  }
}
