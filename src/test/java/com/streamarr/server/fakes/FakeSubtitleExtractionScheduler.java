package com.streamarr.server.fakes;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.repositories.media.SubtitleExtractionPriorityRepository;
import com.streamarr.server.repositories.media.SubtitleExtractionScheduleRepository;
import com.streamarr.server.services.subtitle.SubtitleExtractionRequests;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Holds each media file's scheduled subtitle extraction with its priority. Like the extraction
 * scheduler, it keeps the first request while the media file's extraction is scheduled, and a raise
 * changes only the priority.
 */
public class FakeSubtitleExtractionScheduler
    implements SubtitleExtractionRequests,
        SubtitleExtractionScheduleRepository,
        SubtitleExtractionPriorityRepository {

  private final Map<UUID, Scheduled> scheduled = new ConcurrentHashMap<>();

  /** A scheduled extraction and the priority at which the scheduler claims it. */
  public record Scheduled(
      SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {}

  @Override
  public void request(SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {
    scheduleIfAbsent(request, priority);
  }

  @Override
  public void scheduleIfAbsent(
      SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {
    scheduled.putIfAbsent(request.mediaFileId(), new Scheduled(request, priority));
  }

  @Override
  public boolean tryRaisePriority(UUID mediaFileId, SubtitleExtractionPriority priority) {
    var raised = new AtomicBoolean();
    scheduled.computeIfPresent(
        mediaFileId,
        (_, waiting) -> {
          if (waiting.priority().value() >= priority.value()) {
            return waiting;
          }

          raised.set(true);
          return new Scheduled(waiting.request(), priority);
        });
    return raised.get();
  }

  public Optional<Scheduled> scheduledFor(UUID mediaFileId) {
    return Optional.ofNullable(scheduled.get(mediaFileId));
  }
}
