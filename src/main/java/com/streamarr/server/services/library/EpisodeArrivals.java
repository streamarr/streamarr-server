package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeGroup;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.AddedTimes;
import com.streamarr.server.services.events.library.CollectablesChangedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;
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

  // PostgreSQL's protocol binds at most 65,535 parameters to one query.
  private static final int MAX_EPISODE_IDS_PER_CLEANUP_QUERY = 10_000;

  private final EpisodeRepository episodes;
  private final MediaFileRepository files;
  private final ApplicationEventPublisher events;
  private final Clock clock;
  private final AddedTimes addedTimes;

  @Transactional
  public MediaFileStatus attach(UUID episodeId, MediaFile file, String filenameTitle) {
    episodes.lockSeriesOf(Set.of(episodeId));
    var episode = episodes.findForUpdateById(episodeId).orElseThrow();
    var series = episode.getSeason().getSeries();
    var before = episodes.arrivalGroups(EpisodeGroup.windowStarts(List.of(series)));
    addedTimes.arrive(episode, file);

    episode.attachFile(file, filenameTitle);
    files.saveAndFlush(file);
    updateParents(Map.of(series, List.of(episode)), before);
    events.publishEvent(new CollectablesChangedEvent(Set.of(episodeId)));
    return file.getStatus();
  }

  /** Returns the removed files. A file that arrived or went since it was read changes nothing. */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<MediaFile> remove(List<MediaFile> missing) {
    episodes.lockSeriesOf(itemIds(missing));
    var removed = files.lockUnmovedFiles(missing);
    var itemIds = itemIds(removed);
    var affected =
        itemIds.stream()
            .gather(Gatherers.windowFixed(MAX_EPISODE_IDS_PER_CLEANUP_QUERY))
            .flatMap(batch -> episodes.findWithSeriesByIdIn(batch).stream())
            .toList();
    var shows =
        affected.stream().map(episode -> episode.getSeason().getSeries()).distinct().toList();
    var before = episodes.arrivalGroups(EpisodeGroup.windowStarts(shows));

    files.deleteAll(removed);
    files.flush();
    var remaining = files.findDistinctMediaIdsByMediaIdIn(itemIds);
    var now = clock.instant();
    var withoutFiles = affected.stream().filter(item -> !remaining.contains(item.getId())).toList();
    withoutFiles.forEach(item -> item.setLostFilesAt(now));
    updateParents(
        withoutFiles.stream().collect(Collectors.groupingBy(item -> item.getSeason().getSeries())),
        before);
    return removed;
  }

  private static Set<UUID> itemIds(List<MediaFile> files) {
    return files.stream()
        .map(MediaFile::getMediaId)
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
  }

  private void updateParents(Map<Series, List<Episode>> changed, Map<UUID, EpisodeGroup> before) {
    if (changed.isEmpty()) {
      return;
    }

    var dates = episodes.newestBySeason(changed.keySet().stream().map(Series::getId).toList());
    changed.forEach((series, items) -> {
      var newest = dates.getOrDefault(series.getId(), Map.of());
      series.setAddedAt(newest.values().stream().max(Instant::compareTo).orElse(null));
      items.stream()
          .map(Episode::getSeason)
          .distinct()
          .forEach(season -> season.setAddedAt(newest.get(season.getId())));
    });

    var after = episodes.arrivalGroups(EpisodeGroup.windowStarts(changed.keySet()));
    for (var series : changed.keySet()) {
      var id = series.getId();
      if (!Objects.equals(before.get(id), after.get(id))) {
        events.publishEvent(new RecentlyAddedMediaChangedEvent(series.getLibrary().getId(), id));
      }
    }
  }
}
