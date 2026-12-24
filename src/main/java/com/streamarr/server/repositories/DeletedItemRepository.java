package com.streamarr.server.repositories;

import com.streamarr.server.domain.media.DeletedItem;
import java.time.Instant;
import java.util.Optional;

public interface DeletedItemRepository {
  void save(DeletedItem deletedItem);

  Optional<DeletedItem> consume(DeletedItem.Key key);

  void deleteExpiredBefore(Instant cutoff);
}
