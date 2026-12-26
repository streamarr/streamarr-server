package com.streamarr.server.services;

import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.pagination.PagedList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** A Library's series that a filter admits, in the filter's sort order. */
@Component
@RequiredArgsConstructor
public class LibrarySeriesList implements PagedList<Series, VisibleItems> {

  private final SeriesRepository seriesRepository;

  @Override
  public ListOrder order(VisibleItems items) {
    return items.filter().listOrder();
  }

  @Override
  public List<Row<Series>> rowsBeyond(VisibleItems items, Seek seek) {
    return seriesRepository.rowsInLibrary(items, seek);
  }
}
