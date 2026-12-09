package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.UncheckedIOException;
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

  static final String FILE_CHECKS_METRIC = "streamarr.subtitles.file_checks";

  private final SubtitleExtractionRepository repository;
  private final SubtitleDocumentStore store;
  private final MeterRegistry meterRegistry;

  /**
   * Reads the media file's stored subtitle extraction of this source snapshot, without writing.
   * Empty when none is stored, or the stored one read another snapshot or lacks a file. A file
   * check that fails reads it.
   */
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return repository.findCurrent(mediaFileId, snapshot).filter(this::holdsEveryFile);
  }

  /**
   * Whether the media file's stored subtitle extraction read these inputs and no file it lists is
   * missing. A stored one that lacks a file is dropped, so that a new extraction can replace it.
   */
  public boolean holdsExtractionOf(UUID mediaFileId, SubtitleExtractionInputs inputs) {
    var stored = repository.findCurrent(mediaFileId, inputs.snapshot());
    if (stored.isPresent() && !holdsEveryFile(stored.get())) {
      countFileCheck("missing");
      drop(stored.get());
      return false;
    }

    return stored
        .filter(extraction -> extraction.inputsDigest().equals(inputs.digest()))
        .isPresent();
  }

  // A check that fails keeps the extraction: the failure says nothing about a missing file.
  private boolean holdsEveryFile(SubtitleExtraction extraction) {
    try {
      return store.holdsEveryFile(extraction);
    } catch (UncheckedIOException failure) {
      log.warn(
          "Could not check the subtitle files of media file {}; its extraction stays",
          extraction.mediaFileId(),
          failure);
      countFileCheck("failed");
      return true;
    }
  }

  private void drop(SubtitleExtraction extraction) {
    if (repository.drop(extraction.mediaFileId(), extraction.attemptId())) {
      log.info(
          "Dropped the subtitle extraction of media file {}: a file of it is missing",
          extraction.mediaFileId());
    }
  }

  private void countFileCheck(String outcome) {
    meterRegistry.counter(FILE_CHECKS_METRIC, "outcome", outcome).increment();
  }
}
