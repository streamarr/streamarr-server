package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Movie.MOVIE;
import static com.streamarr.server.jooq.generated.tables.Series.SERIES;
import static org.jooq.impl.DSL.count;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.Record3;
import org.jooq.Select;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class JooqVisibleItemCountRepository implements VisibleItemCountRepository {

  private final DSLContext dsl;

  @Override
  public List<LibraryMetadata> countByLetter(
      Collection<UUID> libraryIds, ContentVisibilityPolicy visibility) {
    return movies(libraryIds, visibility)
        .unionAll(series(libraryIds, visibility))
        .fetch(JooqVisibleItemCountRepository::countedLetter);
  }

  private Select<Record3<UUID, String, Integer>> movies(
      Collection<UUID> libraryIds, ContentVisibilityPolicy visibility) {
    var letter = JooqQueryHelper.alphabetLetterField();
    return dsl.select(BASE_COLLECTABLE.LIBRARY_ID, letter, count())
        .from(BASE_COLLECTABLE)
        .join(MOVIE)
        .on(MOVIE.ID.eq(BASE_COLLECTABLE.ID))
        .where(BASE_COLLECTABLE.LIBRARY_ID.in(libraryIds))
        .and(ContentVisibilityConditions.showsMovie(visibility))
        .groupBy(BASE_COLLECTABLE.LIBRARY_ID, letter);
  }

  private Select<Record3<UUID, String, Integer>> series(
      Collection<UUID> libraryIds, ContentVisibilityPolicy visibility) {
    var letter = JooqQueryHelper.alphabetLetterField();
    return dsl.select(BASE_COLLECTABLE.LIBRARY_ID, letter, count())
        .from(BASE_COLLECTABLE)
        .join(SERIES)
        .on(SERIES.ID.eq(BASE_COLLECTABLE.ID))
        .where(BASE_COLLECTABLE.LIBRARY_ID.in(libraryIds))
        .and(ContentVisibilityConditions.showsSeries(visibility))
        .groupBy(BASE_COLLECTABLE.LIBRARY_ID, letter);
  }

  private static LibraryMetadata countedLetter(Record3<UUID, String, Integer> counted) {
    return LibraryMetadata.builder()
        .libraryId(counted.value1())
        .letter(AlphabetLetter.valueOf(counted.value2()))
        .itemCount(counted.value3())
        .build();
  }
}
