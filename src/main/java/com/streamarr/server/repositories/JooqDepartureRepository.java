package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.DepartedTitle.DEPARTED_TITLE;
import static com.streamarr.server.jooq.generated.tables.Library.LIBRARY;

import com.streamarr.server.domain.media.Departure;
import com.streamarr.server.jooq.generated.enums.FirstScanPeriod;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqDepartureRepository implements DepartureRepository {
  private final DSLContext dsl;

  @Override
  public void remember(Departure departure) {
    var added = departure.addedAt().atOffset(ZoneOffset.UTC);
    var left = departure.leftAt().atOffset(ZoneOffset.UTC);
    dsl.insertInto(DEPARTED_TITLE)
        .set(DEPARTED_TITLE.LIBRARY_ID, departure.key().libraryId())
        .set(DEPARTED_TITLE.PROVIDER_ID, departure.key().providerId())
        .set(DEPARTED_TITLE.ADDED_AT, added)
        .set(DEPARTED_TITLE.LEFT_AT, left)
        .onConflict(DEPARTED_TITLE.LIBRARY_ID, DEPARTED_TITLE.PROVIDER_ID)
        .doUpdate()
        .set(DEPARTED_TITLE.ADDED_AT, added)
        .set(DEPARTED_TITLE.LEFT_AT, left)
        .execute();
  }

  @Override
  public Optional<Departure> take(Departure.Key key) {
    return dsl.deleteFrom(DEPARTED_TITLE)
        .where(DEPARTED_TITLE.LIBRARY_ID.eq(key.libraryId()))
        .and(DEPARTED_TITLE.PROVIDER_ID.eq(key.providerId()))
        .returning()
        .fetchOptional(
            row -> new Departure(key, row.getAddedAt().toInstant(), row.getLeftAt().toInstant()));
  }

  @Override
  public void deleteExpiredBefore(Instant cutoff) {
    dsl.deleteFrom(DEPARTED_TITLE)
        .using(LIBRARY)
        .where(DEPARTED_TITLE.LIBRARY_ID.eq(LIBRARY.ID))
        .and(LIBRARY.FIRST_SCAN_PERIOD.eq(FirstScanPeriod.CLOSED))
        .and(DEPARTED_TITLE.LEFT_AT.lt(cutoff.atOffset(ZoneOffset.UTC)))
        .execute();
  }
}
