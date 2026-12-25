package com.streamarr.server.services.library;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.EpisodeGroup;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.MediaFileFilter;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.visibility.VisibleItems;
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
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.pagination.LibraryItemPager;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
  public ListPage<RecentlyAddedMedia> page(
      AuthenticatedIdentity identity, Library library, PageRequest request) {
    var items = items(library.getId(), identity);
    if (library.getType() == MediaType.SERIES) {
      var page = LibraryItemPager.page(new LibrarySeriesList(series), items, request);
      var bySeriesId = mediaBySeriesId(page.rows());
      return page.map(show -> bySeriesId.get(show.getId()));
    }

    return LibraryItemPager.page(new LibraryMoviesList(movies), items, request)
        .map(RecentlyAddedMedia::movie);
  }

  private Map<UUID, RecentlyAddedMedia> mediaBySeriesId(List<Row<Series>> rows) {
    var shows = rows.stream().map(Row::item).toList();
    var groups = episodes.arrivalGroups(EpisodeGroup.windowStarts(shows));
    var episodeIds =
        groups.values().stream().map(EpisodeGroup::onlyEpisodeId).filter(Objects::nonNull).toList();
    var seasonIds =
        groups.values().stream()
            .filter(group -> group.onlyEpisodeId() == null)
            .map(EpisodeGroup::onlySeasonId)
            .filter(Objects::nonNull)
            .toList();
    var items = new HashMap<UUID, BaseCollectable<?>>();
    shows.forEach(show -> items.put(show.getId(), show));
    episodes.findAllById(episodeIds).forEach(episode -> items.put(episode.getId(), episode));
    seasons.findAllById(seasonIds).forEach(season -> items.put(season.getId(), season));
    var bySeriesId = new HashMap<UUID, RecentlyAddedMedia>();
    groups.forEach((id, group) ->
        bySeriesId.put(id, RecentlyAddedMedia.series(id, group, items.get(group.itemId(id)))));
    return bySeriesId;
  }

  private VisibleItems items(UUID libraryId, AuthenticatedIdentity identity) {
    var filter =
        MediaFilter.builder()
            .libraryId(libraryId)
            .profileId(authorization.requireProfile(identity))
            .sortBy(OrderMediaBy.ADDED)
            .sortDirection(SortDirection.DESC)
            .fileFilter(MediaFileFilter.WITH_FILES)
            .build();
    return new VisibleItems(filter, authorization.contentVisibility(identity));
  }

  /** The changed title's row, when the Profile's list holds the title. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Row<RecentlyAddedMedia>> changedRow(
      AuthenticatedIdentity identity, RecentlyAddedMediaChangedEvent change) {
    var scope = items(change.libraryId(), identity).listScope();
    var id = change.itemId();
    var library =
        libraries
            .findById(change.libraryId())
            .orElseThrow(() -> new LibraryNotFoundException(change.libraryId()));
    if (library.getType() == MediaType.SERIES) {
      return series
          .rowInLibrary(id, scope)
          .map(row -> new Row<>(mediaBySeriesId(List.of(row)).get(id), row.position()));
    }

    return movies
        .rowInLibrary(id, scope)
        .map(row -> new Row<>(RecentlyAddedMedia.movie(row.item()), row.position()));
  }
}
