package com.streamarr.server.services.library;

import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.services.pagination.PagedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** A library's ended operations, the most recent end first. */
@Component
@RequiredArgsConstructor
public class LibraryOperationHistoryList implements PagedList<LibraryOperation, UUID> {

  private static final ListOrder MOST_RECENT_END_FIRST =
      ListOrder.builder().valueKind(SortValueKind.INSTANT).direction(SortDirection.DESC).build();

  private final LibraryOperationRepository libraryOperations;

  @Override
  public ListOrder order(UUID libraryId) {
    return MOST_RECENT_END_FIRST;
  }

  @Override
  public List<Row<LibraryOperation>> rowsBeyond(UUID libraryId, Seek seek) {
    return rowsBeyond(Map.of(libraryId, seek)).get(libraryId);
  }

  @Override
  public Map<UUID, List<Row<LibraryOperation>>> rowsBeyond(Map<UUID, Seek> seeksByLibrary) {
    return libraryOperations.endedLibraryOperationsBeyond(seeksByLibrary);
  }
}
