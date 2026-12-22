package com.streamarr.server.services.library;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.EpisodeGroup;
import com.streamarr.server.domain.media.Movie;
import java.time.Instant;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

@Builder
public record RecentlyAddedMedia(
    @NonNull UUID id,
    @NonNull Instant addedAt,
    @NonNull BaseCollectable<?> target,
    Integer episodeCount) {
  static RecentlyAddedMedia movie(Movie movie) {
    return builder().id(movie.getId()).addedAt(movie.getAddedAt()).target(movie).build();
  }

  static RecentlyAddedMedia series(UUID id, EpisodeGroup group, BaseCollectable<?> target) {
    return builder()
        .id(id)
        .addedAt(group.addedAt())
        .target(target)
        .episodeCount(group.episodeCount())
        .build();
  }
}
