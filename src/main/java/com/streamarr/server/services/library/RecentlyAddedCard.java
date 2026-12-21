package com.streamarr.server.services.library;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Series;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

@Builder
public record RecentlyAddedCard(
    @NonNull UUID id,
    @NonNull Instant addedAt,
    @NonNull BaseCollectable<?> target,
    Integer episodeCount) {
  static RecentlyAddedCard movie(Movie movie) {
    return builder().id(movie.getId()).addedAt(movie.getAddedAt()).target(movie).build();
  }

  static Instant groupStart(Series series) {
    return series.getAddedAt().minus(Duration.ofDays(1));
  }

  static RecentlyAddedCard series(Series series, List<Episode> playable) {
    var start = groupStart(series);
    var group = playable.stream().filter(episode -> !episode.getAddedAt().isBefore(start)).toList();
    return builder()
        .id(series.getId())
        .addedAt(series.getAddedAt())
        .target(target(series, group))
        .episodeCount(group.size())
        .build();
  }

  private static BaseCollectable<?> target(Series series, List<Episode> group) {
    var first = group.getFirst();
    if (group.size() == 1) {
      return first;
    }

    var season = first.getSeason();
    return group.stream().allMatch(e -> e.getSeason().getId().equals(season.getId()))
        ? season
        : series;
  }
}
