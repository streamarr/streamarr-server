package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.ProbedMediaFile;
import java.util.List;
import java.util.UUID;

@FunctionalInterface
public interface ProbedMediaFileRepository {

  /**
   * Up to {@code limit} media files with a successful stored probe outcome whose ids PostgreSQL
   * orders after {@code after}, in that order.
   */
  List<ProbedMediaFile> findPageAfter(UUID after, int limit);
}
