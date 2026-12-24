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
    @NonNull BaseCollectable<?> item,
    Integer episodeCount) {
  static RecentlyAddedMedia movie(Movie movie) {
    return builder().id(movie.getId()).addedAt(movie.getAddedAt()).item(movie).build();
  }

  static RecentlyAddedMedia series(UUID id, EpisodeGroup group, BaseCollectable<?> item) {
    return builder()
        .id(id)
        .addedAt(group.addedAt())
        .item(item)
        .episodeCount(group.episodeCount())
        .build();
  }
}
