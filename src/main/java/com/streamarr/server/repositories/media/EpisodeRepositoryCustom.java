package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.EpisodeGroup;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface EpisodeRepositoryCustom {

  void lockSeasonForRefresh(UUID seasonId);

  void lockSeasonForEpisodeInsert(UUID seasonId);

  /** Episode IDs with at least one file, grouped by season. */
  Map<UUID, List<UUID>> findEpisodeIdsBySeasonIds(Collection<UUID> seasonIds);

  void lockSeriesOf(Collection<UUID> episodeIds);

  /** Latest playable arrival in each season, grouped by series. */
  Map<UUID, Map<UUID, Instant>> newestBySeason(Collection<UUID> seriesIds);

  /** One summary per series, using that series' inclusive lower bound. */
  Map<UUID, EpisodeGroup> arrivalGroups(Map<UUID, Instant> starts);
}
