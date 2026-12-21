package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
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
  public Map<UUID, List<UUID>> findEpisodeIdsBySeasonIds(Collection<UUID> seasonIds) {
    return dsl.select(EPISODE.ID, EPISODE.SEASON_ID)
        .from(EPISODE)
        .where(EPISODE.SEASON_ID.in(seasonIds))
        .and(MediaFileConditions.hasFiles(EPISODE.ID))
        .fetchGroups(EPISODE.SEASON_ID, EPISODE.ID);
  }

  @Override
  public void lockSeriesOf(Collection<UUID> episodeIds) {
    var seriesIds =
        dsl.select(SEASON.SERIES_ID)
            .from(EPISODE)
            .join(SEASON)
            .on(SEASON.ID.eq(EPISODE.SEASON_ID))
            .where(EPISODE.ID.in(episodeIds));
    dsl.select(BASE_COLLECTABLE.ID)
        .from(BASE_COLLECTABLE)
        .where(BASE_COLLECTABLE.ID.in(seriesIds))
        .orderBy(BASE_COLLECTABLE.ID)
        .forNoKeyUpdate()
        .fetch();
  }
}
