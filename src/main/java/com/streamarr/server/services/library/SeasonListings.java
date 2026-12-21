package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.Season;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;

/** Files in a discovery share one provider check and one committed result per season. */
@RequiredArgsConstructor
public final class SeasonListings {
  private record Key(UUID seriesId, int number) {}

  private final Map<UUID, Season> legacySeasons;
  private final Map<Key, CompletableFuture<MetadataFetchOutcome<Season>>> checked =
      new ConcurrentHashMap<>();

  Optional<Season> legacySeason(UUID episodeId) {
    return Optional.ofNullable(episodeId).map(legacySeasons::get);
  }

  record Lookup(MetadataFetchOutcome<Season> outcome, boolean loaded) {}

  Lookup once(UUID seriesId, int number, Supplier<MetadataFetchOutcome<Season>> load) {
    var key = new Key(seriesId, number);
    var pending = new CompletableFuture<MetadataFetchOutcome<Season>>();
    var existing = checked.putIfAbsent(key, pending);
    if (existing != null) {
      return new Lookup(existing.join(), false);
    }

    try {
      var result = load.get();
      pending.complete(result);
      if (result instanceof MetadataFetchOutcome.Failed<?>) {
        checked.remove(key, pending);
      }

      return new Lookup(result, true);
    } finally {
      if (!pending.isDone()) {
        checked.remove(key, pending);
        pending.cancel(false);
      }
    }
  }
}
