package com.streamarr.server.services;

import com.google.common.base.Ascii;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.media.Departure;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.repositories.DepartureRepository;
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
  private final DepartureRepository departures;
  private final Clock clock;

  public void remember(BaseCollectable<?> item) {
    if (item.getAddedAt() == null) {
      return;
    }

    key(item)
        .ifPresent(id ->
            departures.remember(
                new Departure(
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

    var departure = key(item).flatMap(departures::take);
    item.setReturned(departure.isPresent());
    item.setAddedAt(
        departure
            .map(previous -> restored(previous.leftAt(), previous.addedAt(), discovered))
            .orElse(file.getModifiedAt() == null ? discovered : file.getModifiedAt()));
  }

  private static Optional<Departure.Key> key(BaseCollectable<?> item) {
    if (item instanceof Episode episode) {
      var season = episode.getSeason();
      return key(season.getSeries())
          .map(series ->
              new Departure.Key(
                  series.libraryId(),
                  series.providerId()
                      + "/"
                      + season.getSeasonNumber()
                      + "/"
                      + episode.getEpisodeNumber()));
    }

    return item.getExternalIds().stream()
        .filter(id -> id.getExternalSourceType() == ExternalSourceType.TMDB)
        .map(id -> new Departure.Key(item.getLibrary().getId(), id.getExternalId()))
        .findFirst();
  }

  private static Instant restored(Instant leftAt, Instant addedAt, Instant discovered) {
    return discovered.isAfter(leftAt.plus(Duration.ofDays(1))) ? discovered : addedAt;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
  @Transactional
  public void purgeExpiredDepartures() {
    departures.deleteExpiredBefore(clock.instant().minus(Duration.ofDays(1)));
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
