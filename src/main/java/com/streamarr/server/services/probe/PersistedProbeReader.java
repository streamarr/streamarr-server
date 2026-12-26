package com.streamarr.server.services.probe;

import com.streamarr.server.domain.media.PersistedProbeOutcome;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.ContradictoryDynamicRangeException;
import com.streamarr.server.exceptions.MalformedKeyframePositionsException;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PersistedProbeReader {

  private final MediaFileContainerInfoRepository repository;

  public Optional<PersistedProbeOutcome> find(UUID mediaFileId) {
    try {
      return repository
          .findByMediaFileId(mediaFileId)
          .filter(outcome -> outcome.isCompatibleWith(ProbeVersion.CURRENT));
    } catch (MalformedKeyframePositionsException | ContradictoryDynamicRangeException _) {
      // Without an outcome, the scheduler requests a probe, and its publication replaces the row.
      return Optional.empty();
    }
  }

  /**
   * Reads what the stored outcome of each listed file says about its container's chapters. A file
   * without a stored outcome reads as {@link ChapterKnowledge.NotReported}.
   */
  @Transactional(readOnly = true)
  public Map<UUID, ChapterKnowledge> findChapters(@NonNull Collection<UUID> mediaFileIds) {
    var stored = repository.findChapterKnowledge(mediaFileIds);
    var chapters = new HashMap<UUID, ChapterKnowledge>();
    mediaFileIds.forEach(mediaFileId ->
        chapters.put(
            mediaFileId, stored.getOrDefault(mediaFileId, new ChapterKnowledge.NotReported())));
    return chapters;
  }
}
