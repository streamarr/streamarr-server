package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;

/** Schedules the durable subtitle extraction of a media file. */
@FunctionalInterface
public interface SubtitleExtractionRequests {

  /**
   * Joins the caller's transaction, so the extraction is scheduled only if it commits. Does nothing
   * while the media file's extraction is already scheduled.
   */
  void request(SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority);
}
