package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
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

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<Episode> findForUpdateById(UUID id);

  @EntityGraph("Episode.series")
  List<Episode> findWithSeriesByIdIn(Collection<UUID> episodeIds);
}
