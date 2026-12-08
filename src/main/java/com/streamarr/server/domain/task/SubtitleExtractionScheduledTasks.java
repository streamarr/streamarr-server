package com.streamarr.server.domain.task;

/** The db-scheduler table that holds scheduled subtitle extractions, and their task name. */
public final class SubtitleExtractionScheduledTasks {

  public static final String TABLE_NAME = "subtitle_extraction_scheduled_tasks";
  public static final String TASK_NAME = "media-file-subtitle-extraction";

  private SubtitleExtractionScheduledTasks() {}
}
