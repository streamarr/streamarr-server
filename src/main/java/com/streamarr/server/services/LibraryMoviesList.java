package com.streamarr.server.services;

import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.pagination.PagedList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** A Library's movies that a filter admits, in the filter's sort order. */
@Component
@RequiredArgsConstructor
public class LibraryMoviesList implements PagedList<Movie, VisibleItems> {

  private final MovieRepository movieRepository;

  @Override
  public ListOrder order(VisibleItems items) {
    return items.filter().listOrder();
  }

  @Override
  public List<Row<Movie>> rowsBeyond(VisibleItems items, Seek seek) {
    return movieRepository.rowsInLibrary(items, seek);
  }
}
