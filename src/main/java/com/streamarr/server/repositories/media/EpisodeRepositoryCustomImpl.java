package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.Season.SEASON;

import com.streamarr.server.domain.media.EpisodeGroup;
import com.streamarr.server.repositories.MediaFileConditions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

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

  @Override
  public Map<UUID, Map<UUID, Instant>> newestBySeason(Collection<UUID> seriesIds) {
    var newest = DSL.max(BASE_COLLECTABLE.ADDED_AT);
    return dsl.select(SEASON.SERIES_ID, EPISODE.SEASON_ID, newest)
        .from(SEASON)
        .join(EPISODE)
        .on(EPISODE.SEASON_ID.eq(SEASON.ID))
        .join(BASE_COLLECTABLE)
        .on(BASE_COLLECTABLE.ID.eq(EPISODE.ID))
        .where(SEASON.SERIES_ID.in(seriesIds))
        .and(MediaFileConditions.hasFiles(EPISODE.ID))
        .groupBy(SEASON.SERIES_ID, EPISODE.SEASON_ID)
        .collect(
            Collectors.groupingBy(
                row -> row.get(SEASON.SERIES_ID),
                Collectors.toMap(
                    row -> row.get(EPISODE.SEASON_ID), row -> row.get(newest).toInstant())));
  }

  @Override
  public Map<UUID, EpisodeGroup> arrivalGroups(Map<UUID, Instant> starts) {
    if (starts.isEmpty()) {
      return Map.of();
    }

    var bounds =
        starts.entrySet().stream()
            .collect(
                Collectors.toMap(
                    Map.Entry::getKey, entry -> entry.getValue().atOffset(ZoneOffset.UTC)));
    var newest = DSL.max(BASE_COLLECTABLE.ADDED_AT);
    var count = DSL.count();
    var onlyEpisode = DSL.when(count.eq(1), DSL.anyValue(EPISODE.ID));
    var onlySeason =
        DSL.when(DSL.countDistinct(EPISODE.SEASON_ID).eq(1), DSL.anyValue(EPISODE.SEASON_ID));
    return dsl.select(SEASON.SERIES_ID, newest, count, onlyEpisode, onlySeason)
        .from(SEASON)
        .join(EPISODE)
        .on(EPISODE.SEASON_ID.eq(SEASON.ID))
        .join(BASE_COLLECTABLE)
        .on(BASE_COLLECTABLE.ID.eq(EPISODE.ID))
        .where(SEASON.SERIES_ID.in(starts.keySet()))
        .and(BASE_COLLECTABLE.ADDED_AT.ge(DSL.choose(SEASON.SERIES_ID).mapValues(bounds)))
        .and(MediaFileConditions.hasFiles(EPISODE.ID))
        .groupBy(SEASON.SERIES_ID)
        .fetchMap(
            SEASON.SERIES_ID,
            row ->
                EpisodeGroup.builder()
                    .addedAt(row.get(newest).toInstant())
                    .episodeCount(row.get(count))
                    .onlyEpisodeId(row.get(onlyEpisode))
                    .onlySeasonId(row.get(onlySeason))
                    .build());
  }
}
