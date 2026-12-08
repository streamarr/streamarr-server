package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Reads the subtitle extraction that a stream session of a media file can serve. */
@Service
@RequiredArgsConstructor
public class SubtitleExtractionReader {

  private final SubtitleExtractionRepository repository;
  private final SubtitleDocumentStore store;

  /**
   * Reads the media file's stored subtitle extraction of this source snapshot. Empty when none is
   * stored, when the stored one read another snapshot, or when a file that it lists is missing from
   * disk, so the media file needs another extraction.
   */
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return repository.findCurrent(mediaFileId, snapshot).filter(store::holdsEveryFile);
  }
}
