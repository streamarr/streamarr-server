package com.streamarr.server.repositories.media;

import static com.streamarr.server.domain.streaming.WatchStatus.UNWATCHED;
import static com.streamarr.server.domain.streaming.WatchStatus.WATCHED;
import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.ExternalIdentifier.EXTERNAL_IDENTIFIER;
import static com.streamarr.server.jooq.generated.tables.Season.SEASON;
import static com.streamarr.server.jooq.generated.tables.Series.SERIES;
import static com.streamarr.server.jooq.generated.tables.SeriesCompany.SERIES_COMPANY;
import static com.streamarr.server.jooq.generated.tables.SeriesDirector.SERIES_DIRECTOR;
import static com.streamarr.server.jooq.generated.tables.SeriesGenre.SERIES_GENRE;
import static com.streamarr.server.jooq.generated.tables.SeriesPerson.SERIES_PERSON;
import static org.jooq.impl.DSL.exists;
import static org.jooq.impl.DSL.inline;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.not;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.selectOne;

import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.MediaFileFilter;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.streaming.CollectableScope;
import com.streamarr.server.domain.streaming.WatchStatus;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.jooq.generated.enums.ExternalSourceType;
import com.streamarr.server.repositories.ContentVisibilityConditions;
import com.streamarr.server.repositories.JooqQueryHelper;
import com.streamarr.server.repositories.Keyset;
import com.streamarr.server.repositories.LastWatchedExpression;
import com.streamarr.server.repositories.MediaFileConditions;
import com.streamarr.server.repositories.WatchStateConditions;
import jakarta.persistence.EntityManager;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;

@RequiredArgsConstructor
public class SeriesRepositoryCustomImpl implements SeriesRepositoryCustom {

  private final DSLContext context;
  private final EntityManager entityManager;

  @Override
  public List<Row<Series>> rowsInLibrary(VisibleItems items, Seek seek) {
    return rows().beyond(keysetOf(items.filter()), listCondition(items), seek);
  }

  @Override
  public Optional<Row<Series>> rowInLibrary(UUID itemId, VisibleItems items) {
    return rows().of(itemId, keysetOf(items.filter()), listCondition(items));
  }

  private LibraryItemRows<Series> rows() {
    return LibraryItemRows.<Series>builder()
        .dsl(context)
        .entityManager(entityManager)
        .kindTable(SERIES)
        .kindId(SERIES.ID)
        .type(Series.class)
        .build();
  }

  private Condition listCondition(VisibleItems items) {
    var filter = items.filter();
    return JooqQueryHelper.libraryCondition(filter.getLibraryId())
        .and(ContentVisibilityConditions.showsSeries(items.visibility()))
        .and(
            JooqQueryHelper.startLetterFilterCondition(filter.getStartLetter(), filter.getSortBy()))
        .and(fileCondition(filter.getFileFilter()))
        .and(filterConditions(filter));
  }

  // A series has an added time exactly while one of its episodes has a file (ADR 0124).
  private static Condition fileCondition(MediaFileFilter fileFilter) {
    return switch (fileFilter) {
      case ANY -> noCondition();
      case WITH_FILES -> BASE_COLLECTABLE.ADDED_AT.isNotNull();
    };
  }

  @Override
  public Set<UUID> findUnmatchedSeriesIds(Collection<UUID> seriesIds) {
    return context
        .select(SERIES.ID)
        .from(SERIES)
        .where(SERIES.ID.in(seriesIds))
        .andNotExists(
            selectOne()
                .from(EXTERNAL_IDENTIFIER)
                .where(EXTERNAL_IDENTIFIER.ENTITY_ID.eq(SERIES.ID)))
        .fetchSet(SERIES.ID);
  }

  public Optional<Series> findInLibraryByTmdbId(UUID libraryId, String tmdbId) {
    var query =
        context
            .select(SERIES.asterisk(), BASE_COLLECTABLE.asterisk())
            .from(SERIES)
            .innerJoin(BASE_COLLECTABLE)
            .on(SERIES.ID.eq(BASE_COLLECTABLE.ID))
            .join(EXTERNAL_IDENTIFIER)
            .on(EXTERNAL_IDENTIFIER.ENTITY_ID.eq(SERIES.ID))
            .where(
                EXTERNAL_IDENTIFIER
                    .EXTERNAL_SOURCE_TYPE
                    .eq(inline(ExternalSourceType.TMDB))
                    .and(EXTERNAL_IDENTIFIER.EXTERNAL_ID.eq(tmdbId))
                    .and(BASE_COLLECTABLE.LIBRARY_ID.eq(libraryId)))
            .limit(1);

    List<Series> results = JooqQueryHelper.nativeQuery(entityManager, query, Series.class);

    if (results.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(results.getFirst());
  }

  private Condition filterConditions(MediaFilter filter) {
    var condition = noCondition();

    condition =
        condition.and(
            JooqQueryHelper.semiJoinCondition(
                SERIES.ID,
                SERIES_GENRE,
                SERIES_GENRE.SERIES_ID,
                SERIES_GENRE.GENRE_ID,
                filter.getGenreIds()));

    condition =
        condition.and(JooqQueryHelper.yearCondition(SERIES.FIRST_AIR_DATE, filter.getYears()));

    condition =
        condition.and(
            JooqQueryHelper.contentRatingCondition(
                SERIES.CONTENT_RATING_VALUE, filter.getContentRatings()));

    condition =
        condition.and(
            JooqQueryHelper.semiJoinCondition(
                SERIES.ID,
                SERIES_COMPANY,
                SERIES_COMPANY.SERIES_ID,
                SERIES_COMPANY.COMPANY_ID,
                filter.getStudioIds()));

    condition =
        condition.and(
            JooqQueryHelper.semiJoinCondition(
                SERIES.ID,
                SERIES_DIRECTOR,
                SERIES_DIRECTOR.SERIES_ID,
                SERIES_DIRECTOR.PERSON_ID,
                filter.getDirectorIds()));

    condition =
        condition.and(
            JooqQueryHelper.semiJoinCondition(
                SERIES.ID,
                SERIES_PERSON,
                SERIES_PERSON.SERIES_ID,
                SERIES_PERSON.PERSON_ID,
                filter.getCastMemberIds()));

    condition = condition.and(JooqQueryHelper.unmatchedCondition(filter.getUnmatched()));
    condition = condition.and(watchStatusCondition(filter));

    return condition;
  }

  private Condition watchStatusCondition(MediaFilter filter) {
    var watchStatus = filter.getWatchStatus();
    if (watchStatus == null) {
      return noCondition();
    }

    var profileId = requireProfileId(filter.getProfileId());

    var fullyWatched = seriesHasEpisodes().and(not(anyEpisodeOfSeriesIsNot(profileId, WATCHED)));
    var fullyUnwatched = not(anyEpisodeOfSeriesIsNot(profileId, UNWATCHED));

    return switch (watchStatus) {
      case WATCHED -> fullyWatched;
      case IN_PROGRESS -> not(fullyWatched).and(not(fullyUnwatched));
      case UNWATCHED -> fullyUnwatched;
    };
  }

  private static Condition seriesHasEpisodes() {
    return anyEpisodeOfSeries(noCondition());
  }

  private static Condition anyEpisodeOfSeriesIsNot(UUID profileId, WatchStatus status) {
    return anyEpisodeOfSeries(
        not(WatchStateConditions.watchStatusIs(profileId, EPISODE.ID, status)));
  }

  private static Condition anyEpisodeOfSeries(Condition episodeCondition) {
    return exists(
        select(EPISODE.ID)
            .from(EPISODE)
            .innerJoin(SEASON)
            .on(EPISODE.SEASON_ID.eq(SEASON.ID))
            .where(SEASON.SERIES_ID.eq(BASE_COLLECTABLE.ID).and(episodeCondition))
            .and(MediaFileConditions.hasFiles(EPISODE.ID)));
  }

  private static Field<OffsetDateTime> lastWatchedAt(MediaFilter filter) {
    return LastWatchedExpression.lastWatchedAt(
        requireProfileId(filter.getProfileId()), CollectableScope.SERIES, BASE_COLLECTABLE.ID);
  }

  private static UUID requireProfileId(@NonNull UUID profileId) {
    return profileId;
  }

  private Keyset<?> keysetOf(MediaFilter filter) {
    return switch (filter.getSortBy()) {
      case TITLE -> LibraryItemRows.keyset(JooqQueryHelper.titleSortField(), BASE_COLLECTABLE.ID);
      case ADDED -> LibraryItemRows.added();
      case RELEASE_DATE -> LibraryItemRows.keyset(SERIES.FIRST_AIR_DATE, SERIES.ID);
      case RUNTIME -> LibraryItemRows.keyset(SERIES.RUNTIME, SERIES.ID);
      case LAST_WATCHED -> LibraryItemRows.keyset(lastWatchedAt(filter), BASE_COLLECTABLE.ID);
    };
  }
}
