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
   * Reads the media file's stored subtitle extraction of this source snapshot, without writing.
   * Empty when none is stored, or the stored one read another snapshot or lacks a file.
   */
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return repository.findCurrent(mediaFileId, snapshot).filter(store::holdsEveryFile);
  }

  /**
   * Whether the media file's stored subtitle extraction read these inputs and every file it lists
   * is on disk. A stored one that lacks a file is dropped, so that a new extraction can replace it.
   */
  public boolean holdsExtractionOf(UUID mediaFileId, SubtitleExtractionInputs inputs) {
    var stored = repository.findCurrent(mediaFileId, inputs.snapshot());
    if (stored.isPresent() && !store.holdsEveryFile(stored.get())) {
      drop(stored.get());
      return false;
    }

    return stored
        .filter(extraction -> extraction.inputsDigest().equals(inputs.digest()))
        .isPresent();
  }

  private void drop(SubtitleExtraction extraction) {
    if (repository.drop(extraction.mediaFileId(), extraction.attemptId())) {
      log.info(
          "Dropped the subtitle extraction of media file {}: a file of it is missing",
          extraction.mediaFileId());
    }
  }
}
