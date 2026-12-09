package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Reads the subtitle extraction that a stream session of a media file can serve. */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubtitleExtractionReader {

  private final SubtitleExtractionRepository repository;
  private final SubtitleDocumentStore store;

  /**
   * Reads the media file's stored subtitle extraction of this source snapshot. Empty when none is
   * stored, or the stored one read another snapshot or lacks a file, which drops it for a new one.
   */
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    var stored = repository.findCurrent(mediaFileId, snapshot);
    if (stored.isEmpty() || store.holdsEveryFile(stored.get())) {
      return stored;
    }

    if (repository.drop(mediaFileId, stored.get().attemptId())) {
      log.info(
          "Dropped the subtitle extraction of media file {}: a file of it is missing", mediaFileId);
    }

    return Optional.empty();
  }

  /**
   * Whether the media file's stored subtitle extraction read these inputs: their snapshot, their
   * extraction version and their tracks, and every file that it lists is on disk.
   */
  public boolean holdsExtractionOf(UUID mediaFileId, SubtitleExtractionInputs inputs) {
    return findCurrent(mediaFileId, inputs.snapshot())
        .filter(extraction -> extraction.inputsDigest().equals(inputs.digest()))
        .isPresent();
  }
}
