package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Movie.MOVIE;
import static com.streamarr.server.jooq.generated.tables.Series.SERIES;
import static org.jooq.impl.DSL.count;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.visibility.CertifiedItemCount;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.Record3;
import org.jooq.Record5;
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

  @Override
  public List<CertifiedItemCount> countByLetterAndCertification(UUID libraryId) {
    return certifiedMovies(libraryId)
        .unionAll(certifiedSeries(libraryId))
        .fetch(JooqVisibleItemCountRepository::countedCertification);
  }

  private Select<Record5<String, String, String, String, Integer>> certifiedMovies(UUID libraryId) {
    var letter = JooqQueryHelper.alphabetLetterField();
    return dsl.select(
            letter,
            MOVIE.CONTENT_RATING_SYSTEM,
            MOVIE.CONTENT_RATING_VALUE,
            MOVIE.CONTENT_RATING_COUNTRY,
            count())
        .from(BASE_COLLECTABLE)
        .join(MOVIE)
        .on(MOVIE.ID.eq(BASE_COLLECTABLE.ID))
        .where(BASE_COLLECTABLE.LIBRARY_ID.eq(libraryId))
        .groupBy(
            letter,
            MOVIE.CONTENT_RATING_SYSTEM,
            MOVIE.CONTENT_RATING_VALUE,
            MOVIE.CONTENT_RATING_COUNTRY);
  }

  private Select<Record5<String, String, String, String, Integer>> certifiedSeries(UUID libraryId) {
    var letter = JooqQueryHelper.alphabetLetterField();
    return dsl.select(
            letter,
            SERIES.CONTENT_RATING_SYSTEM,
            SERIES.CONTENT_RATING_VALUE,
            SERIES.CONTENT_RATING_COUNTRY,
            count())
        .from(BASE_COLLECTABLE)
        .join(SERIES)
        .on(SERIES.ID.eq(BASE_COLLECTABLE.ID))
        .where(BASE_COLLECTABLE.LIBRARY_ID.eq(libraryId))
        .groupBy(
            letter,
            SERIES.CONTENT_RATING_SYSTEM,
            SERIES.CONTENT_RATING_VALUE,
            SERIES.CONTENT_RATING_COUNTRY);
  }

  private static CertifiedItemCount countedCertification(
      Record5<String, String, String, String, Integer> counted) {
    var certifications =
        counted.value3() == null
            ? List.<ContentRating>of()
            : List.of(new ContentRating(counted.value2(), counted.value3(), counted.value4()));
    return new CertifiedItemCount(
        AlphabetLetter.valueOf(counted.value1()), certifications, counted.value5());
  }

  private static LibraryMetadata countedLetter(Record3<UUID, String, Integer> counted) {
    return LibraryMetadata.builder()
        .libraryId(counted.value1())
        .letter(AlphabetLetter.valueOf(counted.value2()))
        .itemCount(counted.value3())
        .build();
  }
}
