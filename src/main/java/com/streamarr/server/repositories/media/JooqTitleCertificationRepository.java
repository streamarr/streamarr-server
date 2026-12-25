package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.Movie.MOVIE;
import static com.streamarr.server.jooq.generated.tables.Season.SEASON;
import static com.streamarr.server.jooq.generated.tables.Series.SERIES;

import com.streamarr.server.domain.media.ContentRating;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.Record4;
import org.jooq.Select;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class JooqTitleCertificationRepository implements TitleCertificationRepository {

  private final DSLContext dsl;

  @Override
  public Map<UUID, List<ContentRating>> findByTitleIds(Collection<UUID> titleIds) {
    return movies(titleIds)
        .unionAll(series(titleIds))
        .unionAll(seasons(titleIds))
        .unionAll(episodes(titleIds))
        .fetch()
        .stream()
        .collect(
            Collectors.toMap(Record4::value1, JooqTitleCertificationRepository::certifications));
  }

  private Select<Record4<UUID, String, String, String>> movies(Collection<UUID> movieIds) {
    return dsl.select(
            MOVIE.ID,
            MOVIE.CONTENT_RATING_SYSTEM,
            MOVIE.CONTENT_RATING_VALUE,
            MOVIE.CONTENT_RATING_COUNTRY)
        .from(MOVIE)
        .where(MOVIE.ID.in(movieIds));
  }

  private Select<Record4<UUID, String, String, String>> series(Collection<UUID> seriesIds) {
    return dsl.select(
            SERIES.ID,
            SERIES.CONTENT_RATING_SYSTEM,
            SERIES.CONTENT_RATING_VALUE,
            SERIES.CONTENT_RATING_COUNTRY)
        .from(SERIES)
        .where(SERIES.ID.in(seriesIds));
  }

  private Select<Record4<UUID, String, String, String>> seasons(Collection<UUID> seasonIds) {
    return dsl.select(
            SEASON.ID,
            SERIES.CONTENT_RATING_SYSTEM,
            SERIES.CONTENT_RATING_VALUE,
            SERIES.CONTENT_RATING_COUNTRY)
        .from(SEASON)
        .join(SERIES)
        .on(SERIES.ID.eq(SEASON.SERIES_ID))
        .where(SEASON.ID.in(seasonIds));
  }

  private Select<Record4<UUID, String, String, String>> episodes(Collection<UUID> episodeIds) {
    return dsl.select(
            EPISODE.ID,
            SERIES.CONTENT_RATING_SYSTEM,
            SERIES.CONTENT_RATING_VALUE,
            SERIES.CONTENT_RATING_COUNTRY)
        .from(EPISODE)
        .join(SEASON)
        .on(SEASON.ID.eq(EPISODE.SEASON_ID))
        .join(SERIES)
        .on(SERIES.ID.eq(SEASON.SERIES_ID))
        .where(EPISODE.ID.in(episodeIds));
  }

  private static List<ContentRating> certifications(Record4<UUID, String, String, String> title) {
    if (title.value3() == null) {
      return List.of();
    }

    return List.of(new ContentRating(title.value2(), title.value3(), title.value4()));
  }
}
