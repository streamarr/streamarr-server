package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;

/** Schedules the durable subtitle extraction of a media file. */
@FunctionalInterface
public interface SubtitleExtractionRequests {

  /**
   * Does nothing while the media file's extraction is already scheduled. Call it outside a
   * transaction: inside one, a concurrent schedule of the same file aborts that transaction.
   */
  void request(SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority);
}
