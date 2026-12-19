package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.task.SubtitleExtractionFailures;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Each media file's subtitle extraction (ADR 0112, ADR 0113): at most one per media file, deleted
 * with the media file. The subtitle documents and fonts stay on disk.
 */
public interface SubtitleExtractionRepository {

  /**
   * Replaces the media file's stored subtitle extraction, with its tracks, lost lines and fonts, in
   * one transaction. Returns {@code false} without writing when the media file is gone, its stored
   * probe outcome lacks this snapshot, or that snapshot's stored extraction has a higher version.
   */
  boolean publish(SubtitleExtraction extraction);

  /**
   * Reads the media file's stored subtitle extraction of this source snapshot. Empty when none is
   * stored or when the stored one read another snapshot.
   */
  Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot);

  /**
   * Whether the media file's stored subtitle extraction read these inputs: their snapshot, their
   * extraction version and their tracks. Reads the database alone.
   */
  default boolean holdsExtractionOf(UUID mediaFileId, SubtitleExtractionInputs inputs) {
    return findCurrent(mediaFileId, inputs.snapshot())
        .filter(extraction -> extraction.inputsDigest().equals(inputs.digest()))
        .isPresent();
  }

  /**
   * Deletes the media file's stored subtitle extraction, with its tracks, lost lines and fonts,
   * while its accepted attempt is this one. Returns whether it deleted it. Locks the media file
   * first, as {@link #publish} does.
   */
  boolean drop(UUID mediaFileId, UUID attemptId);

  /**
   * Locks the media file and reads its stored probe outcome's source snapshot, as {@link #publish}
   * does. Empty when the media file is gone or has no stored outcome. Requires a transaction.
   */
  Optional<SourceFileSnapshot> lockStoredSnapshot(UUID mediaFileId);

  /**
   * Stores that the media file's extraction is scheduled, keeping the failed attempts that its
   * request already counts. Does nothing when the media file is gone.
   */
  void saveRequest(UUID mediaFileId);

  /** Reads the failed attempts of the scheduled extraction. */
  SubtitleExtractionFailures findFailures(UUID mediaFileId);

  /** Stores the failed attempts of the scheduled extraction. */
  void saveFailures(UUID mediaFileId, SubtitleExtractionFailures failures);

  /** Deletes the media file's extraction request, with its failed attempts, once it ends. */
  void deleteRequest(UUID mediaFileId);

  /** The accepted attempt of each media file's stored subtitle extraction, by media file. */
  Map<UUID, UUID> acceptedAttemptIds();
}
