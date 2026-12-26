package com.streamarr.server.services.library;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.exceptions.UnsupportedMediaTypeException;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.library.LibraryItemChangedEvent;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Builder
@RequiredArgsConstructor
public class LibraryContentsService {

  private final LibraryRepository libraries;
  private final MovieRepository movies;
  private final SeriesRepository series;
  private final AuthorizationService authorization;
  private final TitleVisibilityService titleVisibility;

  public UUID requireSubscriptionProfile(AuthenticatedIdentity identity) {
    return authorization.requireViewProfileActivity(identity);
  }

  public Optional<Library> findLibrary(UUID libraryId) {
    return libraries.findById(libraryId);
  }

  /** Whether the Profile may learn of the change. It never learns of a hidden item's changes. */
  public boolean mayLearnOf(AuthenticatedIdentity identity, LibraryItemChangedEvent change) {
    return titleVisibility.mayLearnOfChange(
        identity, change.itemId(), change.formerCertifications());
  }

  /** The changed item's row in the Library's list as the Profile sees it, when it is in there. */
  @Transactional(readOnly = true)
  public Optional<Row<BaseCollectable<?>>> findMatchingRow(
      AuthenticatedIdentity identity, LibraryItemChangedEvent change, MediaFilter filter) {
    var scope = new VisibleItems(filter, authorization.contentVisibility(identity)).listScope();
    return switch (change.kind()) {
      case MOVIE -> movies.rowInLibrary(change.itemId(), scope).map(LibraryContentsService::row);
      case SERIES -> series.rowInLibrary(change.itemId(), scope).map(LibraryContentsService::row);
      default -> throw new UnsupportedMediaTypeException(change.kind().name());
    };
  }

  private static Row<BaseCollectable<?>> row(Row<? extends BaseCollectable<?>> row) {
    return new Row<>(row.item(), row.position());
  }

  /** The changed item as it is now. Empty when it is gone or hidden from the Profile. */
  @Transactional(readOnly = true)
  public Optional<BaseCollectable<?>> findItem(
      AuthenticatedIdentity identity, LibraryItemChangedEvent change) {
    if (!titleVisibility.mayLookUp(identity, change.itemId())) {
      return Optional.empty();
    }

    return switch (change.kind()) {
      case MOVIE -> movies.findById(change.itemId()).map(item -> item);
      case SERIES -> series.findById(change.itemId()).map(item -> item);
      default -> throw new UnsupportedMediaTypeException(change.kind().name());
    };
  }
}
