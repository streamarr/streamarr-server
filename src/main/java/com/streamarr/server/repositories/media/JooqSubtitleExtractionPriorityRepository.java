package com.streamarr.server.repositories.media;

import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
public class JooqSubtitleExtractionPriorityRepository
    implements SubtitleExtractionPriorityRepository {

  private final ScheduledExecutionPriority priorities;

  public JooqSubtitleExtractionPriorityRepository(DSLContext dsl) {
    priorities = new ScheduledExecutionPriority(dsl, SubtitleExtractionScheduledTasks.TABLE_NAME);
  }

  @Override
  public boolean tryRaisePriority(UUID mediaFileId, SubtitleExtractionPriority priority) {
    return priorities.tryRaise(
        TaskInstanceId.of(SubtitleExtractionScheduledTasks.TASK_NAME, mediaFileId.toString()),
        priority.value());
  }
}
