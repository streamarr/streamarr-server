package com.streamarr.server.repositories.media;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface EpisodeRepositoryCustom {

  void lockSeasonForRefresh(UUID seasonId);

  void lockSeasonForEpisodeInsert(UUID seasonId);

  /** Episode IDs with at least one file, grouped by season. */
  Map<UUID, List<UUID>> findEpisodeIdsBySeasonIds(Collection<UUID> seasonIds);
}
