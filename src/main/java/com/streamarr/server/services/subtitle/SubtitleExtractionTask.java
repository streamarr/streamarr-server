package com.streamarr.server.services.subtitle;

import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.services.concurrency.CappedExponentialBackoff;
import java.time.Clock;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** The db-scheduler task that runs subtitle extractions; one instance per media file id. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SubtitleExtractionTask {

  public static Task<SubtitleExtractionTaskRequest> create(
      SubtitleExtractionExecution execution, SubtitleExtractionCompletion completion, Clock clock) {
    return Tasks.custom(
            SubtitleExtractionScheduledTasks.TASK_NAME, SubtitleExtractionTaskRequest.class)
        .onFailure(new CappedExponentialBackoff<>(clock))
        .execute(
            (instance, _) ->
                completion.handlerFor(instance.getData(), execution.execute(instance.getData())));
  }
}
