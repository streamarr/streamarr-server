package com.streamarr.server.fakes;

import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.media.DeletedItem;
import com.streamarr.server.repositories.DeletedItemRepository;
import com.streamarr.server.repositories.LibraryRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class FakeDeletedItemRepository implements DeletedItemRepository {
  private final Map<DeletedItem.Key, DeletedItem> records = new ConcurrentHashMap<>();
  private final LibraryRepository libraries;

  public FakeDeletedItemRepository() {
    this(new FakeLibraryRepository());
  }

  @Override
  public void save(DeletedItem deletedItem) {
    records.put(deletedItem.key(), deletedItem);
  }

  @Override
  public Optional<DeletedItem> consume(DeletedItem.Key key) {
    return Optional.ofNullable(records.remove(key));
  }

  @Override
  public void deleteExpiredBefore(Instant cutoff) {
    records
        .values()
        .removeIf(deletedItem ->
            deletedItem.lostFilesAt().isBefore(cutoff)
                && libraries
                    .findById(deletedItem.key().libraryId())
                    .map(library -> library.getFirstScanPeriod() == FirstScanPeriod.CLOSED)
                    .orElse(true));
  }
}
