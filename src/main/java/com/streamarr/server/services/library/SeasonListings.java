package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.Season;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;

/** Files in a discovery share one provider check and one committed result per season. */
@RequiredArgsConstructor
public final class SeasonListings {
  private record Key(UUID seriesId, int number) {}

  private final Map<UUID, Season> legacySeasons;
  private final Map<Key, MetadataFetchOutcome<Season>> checked = new ConcurrentHashMap<>();

  Optional<Season> legacySeason(UUID episodeId) {
    return Optional.ofNullable(episodeId).map(legacySeasons::get);
  }

  MetadataFetchOutcome<Season> once(
      UUID seriesId, int number, Supplier<MetadataFetchOutcome<Season>> load) {
    return checked.computeIfAbsent(new Key(seriesId, number), _ -> load.get());
  }
}
