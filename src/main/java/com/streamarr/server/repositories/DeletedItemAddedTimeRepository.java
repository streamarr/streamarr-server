package com.streamarr.server.repositories;

import com.streamarr.server.domain.media.DeletedItemAddedTime;
import java.time.Instant;
import java.util.Optional;

public interface DeletedItemAddedTimeRepository {
  void save(DeletedItemAddedTime deletedItemAddedTime);

  Optional<DeletedItemAddedTime> consume(DeletedItemAddedTime.Key key);

  void deleteExpiredBefore(Instant cutoff);
}
