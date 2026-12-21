package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.Episode;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface EpisodeRepository extends JpaRepository<Episode, UUID>, EpisodeRepositoryCustom {

  List<Episode> findBySeasonIdOrderByEpisodeNumber(UUID seasonId);

  List<Episode> findBySeasonIdAndFilesIsNotEmptyOrderByEpisodeNumber(UUID seasonId);

  Optional<Episode> findBySeasonIdAndEpisodeNumber(UUID seasonId, int episodeNumber);

  @EntityGraph("Episode.season")
  List<Episode> findBySeasonSeriesIdInAndFilesIsNotEmpty(Collection<UUID> seriesIds);

  @EntityGraph("Episode.season")
  List<Episode> findBySeasonSeriesIdInAndFilesIsNotEmptyAndAddedAtGreaterThanEqual(
      Collection<UUID> seriesIds, Instant start);
}
