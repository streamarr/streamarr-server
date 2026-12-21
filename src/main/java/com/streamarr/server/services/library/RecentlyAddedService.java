package com.streamarr.server.services.library;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.EpisodeGroup;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.exceptions.LibraryNotFoundException;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.LibraryMoviesList;
import com.streamarr.server.services.LibrarySeriesList;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.library.RecentlyAddedCardChangedEvent;
import com.streamarr.server.services.pagination.LibraryItemPager;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Builder
@RequiredArgsConstructor
public class RecentlyAddedService {
  private final LibraryRepository libraries;
  private final MovieRepository movies;
  private final SeriesRepository series;
  private final EpisodeRepository episodes;
  private final SeasonRepository seasons;
  private final AuthorizationService authorization;

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ListPage<RecentlyAddedCard> page(
      AuthenticatedIdentity identity, Library library, PageRequest request) {
    var filter = filter(library.getId(), authorization.requireProfile(identity));
    if (library.getType() == MediaType.SERIES) {
      var page = LibraryItemPager.page(new LibrarySeriesList(series), filter, request);
      var cards = cards(page.rows());
      return page.map(show -> cards.get(show.getId()));
    }

    return LibraryItemPager.page(new LibraryMoviesList(movies), filter, request)
        .map(RecentlyAddedCard::movie);
  }

  private Map<UUID, RecentlyAddedCard> cards(List<Row<Series>> rows) {
    var shows = rows.stream().map(Row::item).toList();
    var groups = episodes.arrivalGroups(EpisodeGroup.windowStarts(shows));
    var targets = new HashMap<UUID, BaseCollectable<?>>();
    var episodeIds = new ArrayList<UUID>();
    var seasonIds = new ArrayList<UUID>();
    for (var show : shows) {
      var group = groups.get(show.getId());
      if (group.onlyEpisodeId() != null) {
        episodeIds.add(group.onlyEpisodeId());
      } else if (group.onlySeasonId() != null) {
        seasonIds.add(group.onlySeasonId());
      } else {
        targets.put(show.getId(), show);
      }
    }

    episodes.findAllById(episodeIds).forEach(episode -> targets.put(episode.getId(), episode));
    seasons.findAllById(seasonIds).forEach(season -> targets.put(season.getId(), season));
    var cards = new HashMap<UUID, RecentlyAddedCard>();
    groups.forEach((id, group) ->
        cards.put(id, RecentlyAddedCard.series(id, group, targets.get(group.targetId(id)))));
    return cards;
  }

  private static MediaFilter filter(UUID libraryId, UUID profileId) {
    return MediaFilter.builder()
        .libraryId(libraryId)
        .profileId(profileId)
        .sortBy(OrderMediaBy.ADDED)
        .sortDirection(SortDirection.DESC)
        .playableOnly(true)
        .build();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Row<RecentlyAddedCard>> changedRow(
      AuthenticatedIdentity identity, RecentlyAddedCardChangedEvent change) {
    var scope =
        filter(change.libraryId(), authorization.requireViewProfileActivity(identity)).listScope();
    var id = change.itemId();
    var library =
        libraries
            .findById(change.libraryId())
            .orElseThrow(() -> new LibraryNotFoundException(change.libraryId()));
    if (library.getType() == MediaType.SERIES) {
      return series
          .rowInLibrary(id, scope)
          .map(row -> new Row<>(cards(List.of(row)).get(id), row.position()));
    }

    return movies
        .rowInLibrary(id, scope)
        .map(row -> new Row<>(RecentlyAddedCard.movie(row.item()), row.position()));
  }
}
