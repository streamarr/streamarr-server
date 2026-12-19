package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.jdbc.JdbcTaskRepository;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import java.util.Optional;

/** Names the scheduler that claims the executions of each table. */
final class SchedulerTables {

  private SchedulerTables() {}

  static Optional<ServerScheduler> schedulerOf(String tableName) {
    return Optional.ofNullable(
        switch (tableName) {
          case JdbcTaskRepository.DEFAULT_TABLE_NAME -> ServerScheduler.PROBE;
          case ArtworkSchedulingConfiguration.PRIMARY_TABLE -> ServerScheduler.ARTWORK_PRIMARY;
          case ArtworkSchedulingConfiguration.BACKGROUND_TABLE ->
              ServerScheduler.ARTWORK_BACKGROUND;
          case LibraryOperationScheduler.TABLE_NAME -> ServerScheduler.LIBRARY_OPERATION;
          case KeyframeScanScheduledTasks.TABLE_NAME -> ServerScheduler.KEYFRAME_AND_BITRATE_SCAN;
          case SubtitleExtractionScheduledTasks.TABLE_NAME -> ServerScheduler.SUBTITLE_EXTRACTION;
          default -> null;
        });
  }
}
