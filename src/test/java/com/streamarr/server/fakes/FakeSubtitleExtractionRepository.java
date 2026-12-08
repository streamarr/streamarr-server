package com.streamarr.server.fakes;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds each media file's subtitle extraction. Like PostgreSQL, it publishes an extraction only
 * while the media file's stored probe outcome holds the extraction's source snapshot.
 */
public class FakeSubtitleExtractionRepository implements SubtitleExtractionRepository {

  private final Map<UUID, SourceFileSnapshot> probedSnapshots = new ConcurrentHashMap<>();
  private final Map<UUID, SubtitleExtraction> extractions = new ConcurrentHashMap<>();

  /** Gives the media file a stored probe outcome of this source snapshot. */
  public void storeProbeOutcome(UUID mediaFileId, SourceFileSnapshot snapshot) {
    probedSnapshots.put(mediaFileId, snapshot);
  }

  @Override
  public boolean publish(SubtitleExtraction extraction) {
    if (!extraction.snapshot().equals(probedSnapshots.get(extraction.mediaFileId()))) {
      return false;
    }

    extractions.put(extraction.mediaFileId(), extraction);
    return true;
  }

  @Override
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return Optional.ofNullable(extractions.get(mediaFileId))
        .filter(extraction -> extraction.snapshot().equals(snapshot));
  }
}
