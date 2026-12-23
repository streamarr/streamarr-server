package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.DeletedItemAddedTime.DELETED_ITEM_ADDED_TIME;
import static com.streamarr.server.jooq.generated.tables.Library.LIBRARY;

import com.streamarr.server.domain.media.DeletedItemAddedTime;
import com.streamarr.server.jooq.generated.enums.FirstScanPeriod;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqDeletedItemAddedTimeRepository implements DeletedItemAddedTimeRepository {
  private final DSLContext dsl;

  @Override
  public void save(DeletedItemAddedTime deletedItemAddedTime) {
    var added = deletedItemAddedTime.addedAt().atOffset(ZoneOffset.UTC);
    var left = deletedItemAddedTime.leftAt().atOffset(ZoneOffset.UTC);
    dsl.insertInto(DELETED_ITEM_ADDED_TIME)
        .set(DELETED_ITEM_ADDED_TIME.LIBRARY_ID, deletedItemAddedTime.key().libraryId())
        .set(DELETED_ITEM_ADDED_TIME.PROVIDER_ID, deletedItemAddedTime.key().providerId())
        .set(DELETED_ITEM_ADDED_TIME.ADDED_AT, added)
        .set(DELETED_ITEM_ADDED_TIME.LEFT_AT, left)
        .onConflict(DELETED_ITEM_ADDED_TIME.LIBRARY_ID, DELETED_ITEM_ADDED_TIME.PROVIDER_ID)
        .doUpdate()
        .set(DELETED_ITEM_ADDED_TIME.ADDED_AT, added)
        .set(DELETED_ITEM_ADDED_TIME.LEFT_AT, left)
        .execute();
  }

  @Override
  public Optional<DeletedItemAddedTime> consume(DeletedItemAddedTime.Key key) {
    return dsl.deleteFrom(DELETED_ITEM_ADDED_TIME)
        .where(DELETED_ITEM_ADDED_TIME.LIBRARY_ID.eq(key.libraryId()))
        .and(DELETED_ITEM_ADDED_TIME.PROVIDER_ID.eq(key.providerId()))
        .returning()
        .fetchOptional(row ->
            new DeletedItemAddedTime(
                key, row.getAddedAt().toInstant(), row.getLeftAt().toInstant()));
  }

  @Override
  public void deleteExpiredBefore(Instant cutoff) {
    dsl.deleteFrom(DELETED_ITEM_ADDED_TIME)
        .using(LIBRARY)
        .where(DELETED_ITEM_ADDED_TIME.LIBRARY_ID.eq(LIBRARY.ID))
        .and(LIBRARY.FIRST_SCAN_PERIOD.eq(FirstScanPeriod.CLOSED))
        .and(DELETED_ITEM_ADDED_TIME.LEFT_AT.lt(cutoff.atOffset(ZoneOffset.UTC)))
        .execute();
  }
}
