package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface EpisodeRepository extends JpaRepository<Episode, UUID>, EpisodeRepositoryCustom {

  @Transactional
  default Episode insertPlaceholder(Episode episode) {
    lockSeasonForEpisodeInsert(episode.getSeason().getId());
    return saveAndFlush(episode);
  }

  @EntityGraph("Episode.seriesExternalIds")
  List<Episode> findByLibrary_IdAndListingAndAirDateIsNullAndOverviewIsNullAndRuntimeIsNull(
      UUID libraryId, EpisodeListing listing);

  List<Episode> findBySeasonIdOrderByEpisodeNumber(UUID seasonId);

  List<Episode> findBySeasonIdAndFilesIsNotEmptyOrderByEpisodeNumber(UUID seasonId);

  Optional<Episode> findBySeasonIdAndEpisodeNumber(UUID seasonId, int episodeNumber);
}
