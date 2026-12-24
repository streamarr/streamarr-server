package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.DeletedItem.DELETED_ITEM;
import static com.streamarr.server.jooq.generated.tables.Library.LIBRARY;

import com.streamarr.server.domain.media.DeletedItem;
import com.streamarr.server.jooq.generated.enums.FirstScanPeriod;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqDeletedItemRepository implements DeletedItemRepository {
  private final DSLContext dsl;

  @Override
  public void save(DeletedItem deletedItem) {
    var added = deletedItem.addedAt().atOffset(ZoneOffset.UTC);
    var lostFiles = deletedItem.lostFilesAt().atOffset(ZoneOffset.UTC);
    dsl.insertInto(DELETED_ITEM)
        .set(DELETED_ITEM.LIBRARY_ID, deletedItem.key().libraryId())
        .set(DELETED_ITEM.PROVIDER_ID, deletedItem.key().providerId())
        .set(DELETED_ITEM.ADDED_AT, added)
        .set(DELETED_ITEM.LOST_FILES_AT, lostFiles)
        .onConflict(DELETED_ITEM.LIBRARY_ID, DELETED_ITEM.PROVIDER_ID)
        .doUpdate()
        .set(DELETED_ITEM.ADDED_AT, added)
        .set(DELETED_ITEM.LOST_FILES_AT, lostFiles)
        .execute();
  }

  @Override
  public Optional<DeletedItem> consume(DeletedItem.Key key) {
    return dsl.deleteFrom(DELETED_ITEM)
        .where(DELETED_ITEM.LIBRARY_ID.eq(key.libraryId()))
        .and(DELETED_ITEM.PROVIDER_ID.eq(key.providerId()))
        .returning()
        .fetchOptional(row ->
            new DeletedItem(key, row.getAddedAt().toInstant(), row.getLostFilesAt().toInstant()));
  }

  @Override
  public void deleteExpiredBefore(Instant cutoff) {
    dsl.deleteFrom(DELETED_ITEM)
        .using(LIBRARY)
        .where(DELETED_ITEM.LIBRARY_ID.eq(LIBRARY.ID))
        .and(LIBRARY.FIRST_SCAN_PERIOD.eq(FirstScanPeriod.CLOSED))
        .and(DELETED_ITEM.LOST_FILES_AT.lt(cutoff.atOffset(ZoneOffset.UTC)))
        .execute();
  }
}
