package com.streamarr.server.fakes;

import static java.util.Comparator.comparingInt;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
@NoArgsConstructor(force = true)
public class FakeEpisodeRepository extends FakeJpaRepository<Episode> implements EpisodeRepository {

  private static boolean inSeasons(Episode episode, Collection<UUID> seasonIds) {
    return episode.getSeason() != null && seasonIds.contains(episode.getSeason().getId());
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

  private final MediaFileRepository files;

  @Override
  public List<Episode> findBySeasonSeriesIdInAndFilesIsNotEmpty(Collection<UUID> seriesIds) {
    return database.values().stream()
        .filter(e -> seriesIds.contains(e.getSeason().getSeries().getId()))
        .filter(e ->
            files == null ? !e.getFiles().isEmpty() : !files.findByMediaId(e.getId()).isEmpty())
        .toList();
  }

  @Override
  public void lockSeriesOf(Collection<UUID> episodeIds) {
    // ArrivalTransactionsIT proves the series lock against PostgreSQL.
  }

  @Override
  public List<Episode> findBySeasonSeriesIdInAndFilesIsNotEmptyAndAddedAtGreaterThanEqual(
      Collection<UUID> seriesIds, Instant start) {
    return findBySeasonSeriesIdInAndFilesIsNotEmpty(seriesIds).stream()
        .filter(episode -> !episode.getAddedAt().isBefore(start))
        .toList();
  }
}
