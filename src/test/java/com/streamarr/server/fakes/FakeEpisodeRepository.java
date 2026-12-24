package com.streamarr.server.fakes;

import static java.util.Comparator.comparingInt;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeGroup;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;

@RequiredArgsConstructor
@NoArgsConstructor(force = true)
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

  private final MediaFileRepository files;

  @Override
  public List<Episode> findWithSeriesByIdIn(Collection<UUID> episodeIds) {
    // PostgreSQL's protocol binds at most 65,535 parameters to one query.
    if (episodeIds.size() > 65_535) {
      throw new DataIntegrityViolationException("Too many parameters");
    }

    return findAllById(episodeIds);
  }

  @Override
  public Optional<Episode> findForUpdateById(UUID id) {
    return findById(id);
  }

  @Override
  public void lockSeriesOf(Collection<UUID> episodeIds) {
    // ArrivalTransactionsIT proves the series lock against PostgreSQL.
  }

  private Stream<Episode> playable(Collection<UUID> seriesIds) {
    return database.values().stream()
        .filter(e -> seriesIds.contains(e.getSeason().getSeries().getId()))
        .filter(e ->
            files == null ? !e.getFiles().isEmpty() : !files.findByMediaId(e.getId()).isEmpty());
  }

  @Override
  public Map<UUID, Map<UUID, Instant>> newestBySeason(Collection<UUID> seriesIds) {
    return playable(seriesIds)
        .collect(
            Collectors.groupingBy(
                episode -> episode.getSeason().getSeries().getId(),
                Collectors.toMap(
                    episode -> episode.getSeason().getId(),
                    Episode::getAddedAt,
                    BinaryOperator.maxBy(Instant::compareTo))));
  }

  @Override
  public Map<UUID, EpisodeGroup> arrivalGroups(Map<UUID, Instant> starts) {
    return playable(starts.keySet())
        .filter(e -> !e.getAddedAt().isBefore(starts.get(e.getSeason().getSeries().getId())))
        .collect(
            Collectors.groupingBy(
                episode -> episode.getSeason().getSeries().getId(),
                Collectors.collectingAndThen(
                    Collectors.toList(), FakeEpisodeRepository::summarize)));
  }

  private static EpisodeGroup summarize(List<Episode> group) {
    var seasonIds = group.stream().map(e -> e.getSeason().getId()).distinct().toList();
    return EpisodeGroup.builder()
        .addedAt(group.stream().map(Episode::getAddedAt).max(Instant::compareTo).orElseThrow())
        .episodeCount(group.size())
        .onlyEpisodeId(group.size() == 1 ? group.getFirst().getId() : null)
        .onlySeasonId(seasonIds.size() == 1 ? seasonIds.getFirst() : null)
        .build();
  }
}
