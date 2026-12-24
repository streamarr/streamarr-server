package com.streamarr.server.services;

import com.google.common.base.Ascii;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.media.DeletedItem;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.repositories.DeletedItemRepository;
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
  private final DeletedItemRepository deletedItems;
  private final Clock clock;

  public void saveDeletedItem(BaseCollectable<?> item) {
    if (item.getAddedAt() == null) {
      return;
    }

    key(item)
        .ifPresent(id ->
            deletedItems.save(
                new DeletedItem(
                    id,
                    item.getAddedAt(),
                    item.getLostFilesAt() == null ? clock.instant() : item.getLostFilesAt())));
  }

  public void arrive(BaseCollectable<?> item, MediaFile file) {
    var discovered = Optional.ofNullable(file.getDiscoveredAt()).orElseGet(clock::instant);
    if (item.getLostFilesAt() != null) {
      item.setAddedAt(restored(item.getLostFilesAt(), item.getAddedAt(), discovered));
      item.setReturned(true);
      item.setLostFilesAt(null);
      return;
    }

    if (item.getAddedAt() != null) {
      includeVersion(item, file.getModifiedAt());
      return;
    }

    var deletedItem = key(item).flatMap(deletedItems::consume);
    item.setReturned(deletedItem.isPresent());
    item.setAddedAt(
        deletedItem
            .map(previous -> restored(previous.lostFilesAt(), previous.addedAt(), discovered))
            .orElse(file.getModifiedAt() == null ? discovered : file.getModifiedAt()));
  }

  private static Optional<DeletedItem.Key> key(BaseCollectable<?> item) {
    if (item instanceof Episode episode) {
      var season = episode.getSeason();
      return key(season.getSeries())
          .map(series ->
              new DeletedItem.Key(
                  series.libraryId(),
                  series.providerId()
                      + "/"
                      + season.getSeasonNumber()
                      + "/"
                      + episode.getEpisodeNumber()));
    }

    return item.getExternalIds().stream()
        .filter(id -> id.getExternalSourceType() == ExternalSourceType.TMDB)
        .map(id -> new DeletedItem.Key(item.getLibrary().getId(), id.getExternalId()))
        .findFirst();
  }

  private static Instant restored(Instant lostFilesAt, Instant addedAt, Instant discovered) {
    return discovered.isAfter(lostFilesAt.plus(Duration.ofDays(1))) ? discovered : addedAt;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
  @Transactional
  public void purgeExpiredDeletedItems() {
    deletedItems.deleteExpiredBefore(clock.instant().minus(Duration.ofDays(1)));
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
