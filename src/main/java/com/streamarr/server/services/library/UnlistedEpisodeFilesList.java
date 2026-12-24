package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.pagination.PagedList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class UnlistedEpisodeFilesList implements PagedList<MediaFile, UUID> {

  private final MediaFileRepository mediaFiles;

  @Override
  public ListOrder order(UUID libraryId) {
    return ListOrder.builder().valueKind(SortValueKind.TEXT).direction(SortDirection.ASC).build();
  }

  @Override
  public List<Row<MediaFile>> rowsBeyond(UUID libraryId, Seek seek) {
    return mediaFiles.unlistedEpisodeFilesBeyond(libraryId, seek);
  }
}
