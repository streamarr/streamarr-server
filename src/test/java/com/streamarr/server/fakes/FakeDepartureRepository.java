package com.streamarr.server.fakes;

import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.media.Departure;
import com.streamarr.server.repositories.DepartureRepository;
import com.streamarr.server.repositories.LibraryRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class FakeDepartureRepository implements DepartureRepository {
  private final Map<Departure.Key, Departure> records = new ConcurrentHashMap<>();
  private final LibraryRepository libraries;

  public FakeDepartureRepository() {
    this(new FakeLibraryRepository());
  }

  @Override
  public void remember(Departure departure) {
    records.put(departure.key(), departure);
  }

  @Override
  public Optional<Departure> take(Departure.Key key) {
    return Optional.ofNullable(records.remove(key));
  }

  @Override
  public void deleteExpiredBefore(Instant cutoff) {
    records
        .values()
        .removeIf(departure ->
            departure.leftAt().isBefore(cutoff)
                && libraries
                    .findById(departure.key().libraryId())
                    .map(library -> library.getFirstScanPeriod() == FirstScanPeriod.CLOSED)
                    .orElse(true));
  }
}
