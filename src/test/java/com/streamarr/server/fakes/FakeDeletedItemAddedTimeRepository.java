package com.streamarr.server.fakes;

import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.media.DeletedItemAddedTime;
import com.streamarr.server.repositories.DeletedItemAddedTimeRepository;
import com.streamarr.server.repositories.LibraryRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class FakeDeletedItemAddedTimeRepository implements DeletedItemAddedTimeRepository {
  private final Map<DeletedItemAddedTime.Key, DeletedItemAddedTime> records =
      new ConcurrentHashMap<>();
  private final LibraryRepository libraries;

  public FakeDeletedItemAddedTimeRepository() {
    this(new FakeLibraryRepository());
  }

  @Override
  public void save(DeletedItemAddedTime deletedItemAddedTime) {
    records.put(deletedItemAddedTime.key(), deletedItemAddedTime);
  }

  @Override
  public Optional<DeletedItemAddedTime> consume(DeletedItemAddedTime.Key key) {
    return Optional.ofNullable(records.remove(key));
  }

  @Override
  public void deleteExpiredBefore(Instant cutoff) {
    records
        .values()
        .removeIf(deletedItemAddedTime ->
            deletedItemAddedTime.leftAt().isBefore(cutoff)
                && libraries
                    .findById(deletedItemAddedTime.key().libraryId())
                    .map(library -> library.getFirstScanPeriod() == FirstScanPeriod.CLOSED)
                    .orElse(true));
  }
}
