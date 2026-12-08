package com.streamarr.server.repositories.media;

import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.server.config.SubtitleExtractionScheduler;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.services.subtitle.SubtitleExtractionTask;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
public class JooqSubtitleExtractionPriorityRepository
    implements SubtitleExtractionPriorityRepository {

  private final ScheduledExecutionPriority priorities;

  public JooqSubtitleExtractionPriorityRepository(DSLContext dsl) {
    priorities = new ScheduledExecutionPriority(dsl, SubtitleExtractionScheduler.TABLE_NAME);
  }

  @Override
  public boolean tryRaisePriority(UUID mediaFileId, SubtitleExtractionPriority priority) {
    return priorities.tryRaise(
        TaskInstanceId.of(SubtitleExtractionTask.NAME, mediaFileId.toString()), priority.value());
  }
}
