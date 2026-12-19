package com.streamarr.server.fakes;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.task.SubtitleExtractionFailures;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Holds each media file's subtitle extraction. Like PostgreSQL, it publishes an extraction only
 * while the media file's stored probe outcome holds its snapshot, and never over a higher version
 * of that snapshot.
 */
public class FakeSubtitleExtractionRepository implements SubtitleExtractionRepository {

  private final Map<UUID, SourceFileSnapshot> probedSnapshots = new ConcurrentHashMap<>();
  private final Map<UUID, SubtitleExtraction> extractions = new ConcurrentHashMap<>();
  private final Map<UUID, SubtitleExtractionFailures> failures = new ConcurrentHashMap<>();

  /** Gives the media file a stored probe outcome of this source snapshot. */
  public void storeProbeOutcome(UUID mediaFileId, SourceFileSnapshot snapshot) {
    probedSnapshots.put(mediaFileId, snapshot);
  }

  @Override
  public boolean publish(SubtitleExtraction extraction) {
    if (!extraction.snapshot().equals(probedSnapshots.get(extraction.mediaFileId()))) {
      return false;
    }

    if (holdsAHigherVersion(extraction)) {
      return false;
    }

    extractions.put(extraction.mediaFileId(), extraction);
    return true;
  }

  private boolean holdsAHigherVersion(SubtitleExtraction extraction) {
    return findCurrent(extraction.mediaFileId(), extraction.snapshot())
        .filter(stored -> stored.extractionVersion() > extraction.extractionVersion())
        .isPresent();
  }

  @Override
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return Optional.ofNullable(extractions.get(mediaFileId))
        .filter(extraction -> extraction.snapshot().equals(snapshot));
  }

  @Override
  public boolean drop(UUID mediaFileId, UUID attemptId) {
    var dropped = new AtomicBoolean();
    extractions.computeIfPresent(
        mediaFileId,
        (_, stored) -> {
          if (!stored.attemptId().equals(attemptId)) {
            return stored;
          }

          dropped.set(true);
          return null;
        });
    return dropped.get();
  }

  @Override
  public Optional<SourceFileSnapshot> lockStoredSnapshot(UUID mediaFileId) {
    return Optional.ofNullable(probedSnapshots.get(mediaFileId));
  }

  @Override
  public void saveRequest(UUID mediaFileId) {
    failures.putIfAbsent(mediaFileId, SubtitleExtractionFailures.NONE);
  }

  @Override
  public SubtitleExtractionFailures findFailures(UUID mediaFileId) {
    return failures.getOrDefault(mediaFileId, SubtitleExtractionFailures.NONE);
  }

  @Override
  public void saveFailures(UUID mediaFileId, SubtitleExtractionFailures counted) {
    failures.put(mediaFileId, counted);
  }

  @Override
  public void deleteRequest(UUID mediaFileId) {
    failures.remove(mediaFileId);
  }

  @Override
  public Map<UUID, UUID> acceptedAttemptIds() {
    return extractions.values().stream()
        .collect(
            Collectors.toUnmodifiableMap(
                SubtitleExtraction::mediaFileId, SubtitleExtraction::attemptId));
  }
}
