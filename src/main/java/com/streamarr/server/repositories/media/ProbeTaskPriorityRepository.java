package com.streamarr.server.repositories.media;

import com.github.kagkarlsson.scheduler.task.TaskInstanceId;

@FunctionalInterface
public interface ProbeTaskPriorityRepository {

  /**
   * Raises a probe execution's priority, which a running execution keeps when rescheduled. False
   * without writing when it is missing or already that high. Requires the caller's transaction.
   */
  boolean tryRaisePendingPriority(TaskInstanceId instance, int priority);
}
