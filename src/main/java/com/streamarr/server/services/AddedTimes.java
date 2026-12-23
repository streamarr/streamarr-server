package com.streamarr.server.services;

import com.google.common.base.Ascii;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.media.DeletedItemAddedTime;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.repositories.DeletedItemAddedTimeRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AddedTimes {
  private final DeletedItemAddedTimeRepository deletedItemAddedTimes;
  private final Clock clock;

  public void save(BaseCollectable<?> item) {
    if (item.getAddedAt() == null) {
      return;
    }

    key(item)
        .ifPresent(id ->
            deletedItemAddedTimes.save(
                new DeletedItemAddedTime(
                    id,
                    item.getAddedAt(),
                    item.getLeftAt() == null ? clock.instant() : item.getLeftAt())));
  }

  public void arrive(BaseCollectable<?> item, MediaFile file) {
    var discovered = Optional.ofNullable(file.getDiscoveredAt()).orElseGet(clock::instant);
    if (item.getLeftAt() != null) {
      item.setAddedAt(restored(item.getLeftAt(), item.getAddedAt(), discovered));
      item.setReturned(true);
      item.setLeftAt(null);
      return;
    }

    if (item.getAddedAt() != null) {
      includeVersion(item, file.getModifiedAt());
      return;
    }

    var deletedItemAddedTime = key(item).flatMap(deletedItemAddedTimes::consume);
    item.setReturned(deletedItemAddedTime.isPresent());
    item.setAddedAt(
        deletedItemAddedTime
            .map(previous -> restored(previous.leftAt(), previous.addedAt(), discovered))
            .orElse(file.getModifiedAt() == null ? discovered : file.getModifiedAt()));
  }

  private static Optional<DeletedItemAddedTime.Key> key(BaseCollectable<?> item) {
    if (item instanceof Episode episode) {
      var season = episode.getSeason();
      return key(season.getSeries())
          .map(series ->
              new DeletedItemAddedTime.Key(
                  series.libraryId(),
                  series.providerId()
                      + "/"
                      + season.getSeasonNumber()
                      + "/"
                      + episode.getEpisodeNumber()));
    }

    return item.getExternalIds().stream()
        .filter(id -> id.getExternalSourceType() == ExternalSourceType.TMDB)
        .map(id -> new DeletedItemAddedTime.Key(item.getLibrary().getId(), id.getExternalId()))
        .findFirst();
  }

  private static Instant restored(Instant leftAt, Instant addedAt, Instant discovered) {
    return discovered.isAfter(leftAt.plus(Duration.ofDays(1))) ? discovered : addedAt;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
  @Transactional
  public void purgeExpiredDeletedItemAddedTimes() {
    deletedItemAddedTimes.deleteExpiredBefore(clock.instant().minus(Duration.ofDays(1)));
  }

  private static void includeVersion(BaseCollectable<?> item, Instant modified) {
    if (modified != null
        && !item.isReturned()
        && item.getLibrary().getFirstScanPeriod() == FirstScanPeriod.OPEN
        && modified.isBefore(item.getAddedAt())) {
      item.setAddedAt(modified);
    }
  }

  static boolean changesOrder(String previous, BaseCollectable<?> item) {
    return item.getAddedAt() != null
        && !Ascii.equalsIgnoreCase(
            Objects.toString(previous, ""), Objects.toString(item.getTitleSort(), ""));
  }
}
