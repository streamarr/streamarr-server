package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.ContentRating;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface TitleCertificationRepository {

  /**
   * The certifications of each movie, series, season and episode, by its id. A season and an
   * episode carry those of their series. A title without one maps to an empty list, and an id that
   * names no title is left out.
   */
  Map<UUID, List<ContentRating>> findByTitleIds(Collection<UUID> titleIds);
}
