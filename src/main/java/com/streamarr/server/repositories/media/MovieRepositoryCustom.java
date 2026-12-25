package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.visibility.VisibleItems;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface MovieRepositoryCustom {

  /** The Library's movies the list holds beyond the seek, in the filter's sort order. */
  List<Row<Movie>> rowsInLibrary(VisibleItems items, Seek seek);

  /** The movie's row in its Library's list, when the list holds it. */
  Optional<Row<Movie>> rowInLibrary(UUID itemId, VisibleItems items);

  Optional<Movie> findInLibraryByTmdbId(UUID libraryId, String tmdbId);

  /** Returns the given movie ids whose movie has no provider id. */
  Set<UUID> findUnmatchedMovieIds(Collection<UUID> movieIds);
}
