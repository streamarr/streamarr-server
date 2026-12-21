package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.AddedTimes;
import com.streamarr.server.services.events.library.CollectablesChangedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedCardChangedEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Builder
@RequiredArgsConstructor
public class EpisodeArrivals {
  private final EpisodeRepository episodes;
  private final MediaFileRepository files;
  private final ApplicationEventPublisher events;
  private final Clock clock;
  private final AddedTimes addedTimes;

  @Transactional
  public void attach(UUID episodeId, MediaFile file) {
    episodes.lockSeriesOf(Set.of(episodeId));
    var episode = episodes.findById(episodeId).orElseThrow();
    var series = episode.getSeason().getSeries();
    var before = currentCard(series);
    addedTimes.arrive(episode, file);

    file.setMediaId(episodeId);
    file.setStatus(MediaFileStatus.MATCHED);
    file.setFailureReason(null);
    files.saveAndFlush(file);
    updateParents(List.of(episode), before);
    events.publishEvent(new CollectablesChangedEvent(Set.of(episodeId)));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void remove(List<MediaFile> missing, Set<UUID> itemIds) {
    episodes.lockSeriesOf(itemIds);
    var affected =
        episodes.findAllById(itemIds).stream()
            .collect(Collectors.groupingBy(episode -> episode.getSeason().getSeries()));
    var before =
        affected.keySet().stream().collect(Collectors.toMap(series -> series, this::currentCard));

    files.deleteAll(missing);
    files.flush();
    var remaining = files.findDistinctMediaIdsByMediaIdIn(itemIds);
    var now = clock.instant();
    affected.forEach((series, items) -> {
      var left = items.stream().filter(item -> !remaining.contains(item.getId())).toList();
      if (!left.isEmpty()) {
        left.forEach(item -> item.setLeftAt(now));
        updateParents(left, before.get(series));
      }
    });
  }

  private Optional<RecentlyAddedCard> currentCard(Series series) {
    if (series.getAddedAt() == null) {
      return Optional.empty();
    }

    var arrivals =
        episodes.findBySeasonSeriesIdInAndFilesIsNotEmptyAndAddedAtGreaterThanEqual(
            Set.of(series.getId()), RecentlyAddedCard.groupStart(series));
    return card(series, arrivals);
  }

  private static Optional<RecentlyAddedCard> card(Series series, List<Episode> playable) {
    return playable.isEmpty()
        ? Optional.empty()
        : Optional.of(RecentlyAddedCard.series(series, playable));
  }

  private void updateParents(List<Episode> changed, Optional<RecentlyAddedCard> before) {
    var series = changed.getFirst().getSeason().getSeries();
    var playable = episodes.findBySeasonSeriesIdInAndFilesIsNotEmpty(Set.of(series.getId()));
    series.setAddedAt(newest(playable.stream()));
    var bySeason = playable.stream().collect(Collectors.groupingBy(e -> e.getSeason().getId()));
    changed.stream()
        .map(Episode::getSeason)
        .distinct()
        .forEach(season ->
            season.setAddedAt(newest(bySeason.getOrDefault(season.getId(), List.of()).stream())));

    if (!card(series, playable).equals(before)) {
      events.publishEvent(
          new RecentlyAddedCardChangedEvent(series.getLibrary().getId(), series.getId()));
    }
  }

  private static Instant newest(Stream<Episode> episodes) {
    return episodes.map(Episode::getAddedAt).max(Instant::compareTo).orElse(null);
  }
}
