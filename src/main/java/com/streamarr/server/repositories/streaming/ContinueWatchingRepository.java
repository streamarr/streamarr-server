package com.streamarr.server.repositories.streaming;

import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.visibility.VisibleActivity;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface ContinueWatchingRepository {
  List<Row<UUID>> rowsBeyond(VisibleActivity activity, Seek seek);

  Map<UUID, Instant> findMatchingItems(VisibleActivity activity, Set<UUID> itemIds);
}
