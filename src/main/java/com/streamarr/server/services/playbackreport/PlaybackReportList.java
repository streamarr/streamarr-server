package com.streamarr.server.services.playbackreport;

import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.pagination.PagedList;
import com.streamarr.server.services.pagination.ServerScope;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** The server's playback reports, newest first. */
@Component
@RequiredArgsConstructor
public class PlaybackReportList implements PagedList<StoredPlaybackReport, ServerScope> {

  private static final ListOrder NEWEST_FIRST =
      ListOrder.builder().valueKind(SortValueKind.INSTANT).direction(SortDirection.DESC).build();

  private final PlaybackReportRepository playbackReportRepository;

  @Override
  public ListOrder order(ServerScope scope) {
    return NEWEST_FIRST;
  }

  @Override
  public List<Row<StoredPlaybackReport>> rowsBeyond(ServerScope scope, Seek seek) {
    return playbackReportRepository.rowsBeyond(seek);
  }
}
