package com.streamarr.server.services.identity;

import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.visibility.VisibleActivity;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.services.pagination.PagedList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** One Profile's viewing activity, most recently changed first. */
@Component
@RequiredArgsConstructor
public class ProfileActivityList implements PagedList<SessionProgress, VisibleActivity> {

  private static final ListOrder MOST_RECENT_FIRST =
      ListOrder.builder().valueKind(SortValueKind.INSTANT).direction(SortDirection.DESC).build();

  private final SessionProgressRepository sessionProgressRepository;

  @Override
  public ListOrder order(VisibleActivity activity) {
    return MOST_RECENT_FIRST;
  }

  @Override
  public List<Row<SessionProgress>> rowsBeyond(VisibleActivity activity, Seek seek) {
    return sessionProgressRepository.rowsBeyond(activity, seek);
  }
}
