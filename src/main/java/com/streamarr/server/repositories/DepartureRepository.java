package com.streamarr.server.repositories;

import com.streamarr.server.domain.media.Departure;
import java.time.Instant;
import java.util.Optional;

public interface DepartureRepository {
  void remember(Departure departure);

  Optional<Departure> take(Departure.Key key);

  void deleteExpiredBefore(Instant cutoff);
}
