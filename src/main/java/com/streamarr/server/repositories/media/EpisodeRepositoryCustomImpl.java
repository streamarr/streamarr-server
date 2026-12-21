package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.Season.SEASON;

import com.streamarr.server.repositories.MediaFileConditions;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;

@RequiredArgsConstructor
public class EpisodeRepositoryCustomImpl implements EpisodeRepositoryCustom {

  private final DSLContext dsl;

  @Override
  public void lockSeasonForRefresh(UUID seasonId) {
    dsl.selectOne().from(SEASON).where(SEASON.ID.eq(seasonId)).forUpdate().fetchSingle();
  }

  // Take the foreign key lock before the unique index entry so a refresh cannot wait on the
  // insert while the insert waits on the season. Independent inserts can still run together.
  @Override
  public void lockSeasonForEpisodeInsert(UUID seasonId) {
    dsl.selectOne().from(SEASON).where(SEASON.ID.eq(seasonId)).forKeyShare().fetchSingle();
  }

  @Override
  public Map<UUID, List<UUID>> findEpisodeIdsBySeasonIds(Collection<UUID> seasonIds) {
    return dsl.select(EPISODE.ID, EPISODE.SEASON_ID)
        .from(EPISODE)
        .where(EPISODE.SEASON_ID.in(seasonIds))
        .and(MediaFileConditions.hasFiles(EPISODE.ID))
        .fetchGroups(EPISODE.SEASON_ID, EPISODE.ID);
  }
}
