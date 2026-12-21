package com.streamarr.server.domain.media;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;

/** The playable episodes in the 24 hours ending at a series' newest arrival, inclusive. */
@Builder
public record EpisodeGroup(
    @NonNull Instant addedAt, int episodeCount, UUID onlyEpisodeId, UUID onlySeasonId) {

  public static Map<UUID, Instant> windowStarts(Collection<Series> shows) {
    return shows.stream()
        .filter(show -> show.getAddedAt() != null)
        .collect(
            Collectors.toMap(Series::getId, show -> show.getAddedAt().minus(Duration.ofDays(1))));
  }

  public UUID targetId(UUID seriesId) {
    if (onlyEpisodeId != null) {
      return onlyEpisodeId;
    }

    return onlySeasonId == null ? seriesId : onlySeasonId;
  }
}
