package com.streamarr.server.fakes;

import static java.util.Comparator.comparingInt;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.repositories.media.EpisodeRepository;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

public class FakeEpisodeRepository extends FakeJpaRepository<Episode> implements EpisodeRepository {

  @Override
  public void lockSeasonForRefresh(UUID seasonId) {
    // LibraryWriteConflictIT exercises the refresh lock against a competing PostgreSQL insert.
  }

  @Override
  public void lockSeasonForEpisodeInsert(UUID seasonId) {
    // The fake has no foreign key locks. LibraryWriteConflictIT checks their acquisition order.
  }

  private static boolean inSeasons(Episode episode, Collection<UUID> seasonIds) {
    return episode.getSeason() != null && seasonIds.contains(episode.getSeason().getId());
  }

  @Override
  public List<Episode> findByLibrary_IdAndListingAndAirDateIsNullAndOverviewIsNullAndRuntimeIsNull(
      UUID libraryId, EpisodeListing listing) {
    return database.values().stream()
        .filter(episode -> episode.getLibrary().getId().equals(libraryId))
        .filter(episode ->
            episode.getListing() == listing
                && episode.getOverview() == null
                && episode.getRuntime() == null
                && episode.getAirDate() == null)
        .toList();
  }

  @Override
  public List<Episode> findBySeasonIdOrderByEpisodeNumber(UUID seasonId) {
    return database.values().stream()
        .filter(episode -> inSeasons(episode, List.of(seasonId)))
        .sorted(comparingInt(Episode::getEpisodeNumber))
        .toList();
  }

  @Override
  public List<Episode> findBySeasonIdAndFilesIsNotEmptyOrderByEpisodeNumber(UUID seasonId) {
    return findBySeasonIdOrderByEpisodeNumber(seasonId).stream()
        .filter(episode -> !episode.getFiles().isEmpty())
        .toList();
  }

  @Override
  public Map<UUID, List<UUID>> findEpisodeIdsBySeasonIds(Collection<UUID> seasonIds) {
    return database.values().stream()
        .filter(episode -> inSeasons(episode, seasonIds))
        .filter(episode -> !episode.getFiles().isEmpty())
        .collect(
            Collectors.groupingBy(
                ep -> ep.getSeason().getId(),
                Collectors.mapping(Episode::getId, Collectors.toList())));
  }

  @Override
  public Optional<Episode> findBySeasonIdAndEpisodeNumber(UUID seasonId, int episodeNumber) {
    return database.values().stream()
        .filter(episode ->
            inSeasons(episode, List.of(seasonId)) && episode.getEpisodeNumber() == episodeNumber)
        .findFirst();
  }
}
