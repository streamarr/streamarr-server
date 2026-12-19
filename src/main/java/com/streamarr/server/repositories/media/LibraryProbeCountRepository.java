package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.task.LibraryProbeCounts;
import java.util.UUID;

@FunctionalInterface
public interface LibraryProbeCountRepository {

  /**
   * Counts the library's media files whose probe is requested. A stored result for the requested
   * source counts as saved when it comes from the requested probe version or a newer one.
   */
  LibraryProbeCounts countProbes(UUID libraryId);
}
