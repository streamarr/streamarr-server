package com.streamarr.server.fakes;

import com.streamarr.server.domain.media.ProbedMediaFile;
import com.streamarr.server.repositories.media.ProbedMediaFileRepository;
import com.streamarr.server.support.PostgresUuidOrder;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Holds the media files with a successful stored probe outcome and pages them in id order. */
public class FakeProbedMediaFileRepository implements ProbedMediaFileRepository {

  private final Map<UUID, ProbedMediaFile> files = new ConcurrentHashMap<>();

  public void add(ProbedMediaFile file) {
    files.put(file.mediaFileId(), file);
  }

  @Override
  public List<ProbedMediaFile> findPageAfter(UUID after, int limit) {
    return files.values().stream()
        .filter(file -> PostgresUuidOrder.ORDER.compare(file.mediaFileId(), after) > 0)
        .sorted(Comparator.comparing(ProbedMediaFile::mediaFileId, PostgresUuidOrder.ORDER))
        .limit(limit)
        .toList();
  }
}
