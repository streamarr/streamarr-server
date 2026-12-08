package com.streamarr.server.fakes;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.services.subtitle.SubtitleExtractionRequests;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds each media file's scheduled subtitle extraction with its priority. Like the extraction
 * scheduler, it keeps the first request while the media file's extraction is scheduled.
 */
public class FakeSubtitleExtractionScheduler implements SubtitleExtractionRequests {

  private final Map<UUID, Scheduled> scheduled = new ConcurrentHashMap<>();

  /** A scheduled extraction and the priority at which the scheduler claims it. */
  public record Scheduled(
      SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {}

  @Override
  public void request(SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {
    scheduled.putIfAbsent(request.mediaFileId(), new Scheduled(request, priority));
  }

  public Optional<Scheduled> scheduledFor(UUID mediaFileId) {
    return Optional.ofNullable(scheduled.get(mediaFileId));
  }
}
