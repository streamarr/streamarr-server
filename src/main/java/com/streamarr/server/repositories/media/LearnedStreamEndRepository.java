package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.util.List;
import java.util.UUID;

/**
 * Stream end times learned by job attempts or keyframe packet scans (ADR 0037, early ends), kept
 * apart from probe results so a new probe never discards them.
 */
public interface LearnedStreamEndRepository {

  /**
   * Stores a job attempt's end time while the stored outcome holds its snapshot. The first end for
   * a stream of a snapshot stays; one for another snapshot is replaced.
   */
  boolean store(LearnedStreamEnd learned);

  /** Reads the end times learned for the file's streams at the snapshot. */
  List<LearnedStreamEnd> findFor(UUID mediaFileId, SourceFileSnapshot snapshot);
}
