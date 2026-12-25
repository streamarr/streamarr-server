package com.streamarr.server.fakes;

import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.repositories.media.TitleCertificationRepository;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Holds the certifications of the titles that a test stores in it, and of no other title. */
public final class FakeTitleCertificationRepository implements TitleCertificationRepository {

  private final Map<UUID, List<ContentRating>> certifications = new HashMap<>();

  /** Stores a title with these US certifications, or without any. */
  public void saveTitle(UUID titleId, String... ratings) {
    certifications.put(
        titleId,
        Arrays.stream(ratings).map(rating -> new ContentRating("MPAA", rating, "US")).toList());
  }

  @Override
  public Map<UUID, List<ContentRating>> findByTitleIds(Collection<UUID> titleIds) {
    var found = new HashMap<>(certifications);
    found.keySet().retainAll(titleIds);
    return found;
  }
}
