package com.streamarr.server.fakes;

import com.streamarr.server.domain.visibility.ContentVisibilityFacts;
import com.streamarr.server.repositories.auth.ContentVisibilityFactsRepository;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Holds the facts of one Profile in one Household, and nothing for any other pair. */
public final class FakeContentVisibilityFactsRepository
    implements ContentVisibilityFactsRepository {

  private record Key(UUID profileId, UUID householdId) {}

  private final Map<Key, ContentVisibilityFacts> facts = new HashMap<>();

  public void save(UUID profileId, UUID householdId, ContentVisibilityFacts stored) {
    facts.put(new Key(profileId, householdId), stored);
  }

  @Override
  public Optional<ContentVisibilityFacts> findByProfileIdAndHouseholdId(
      UUID profileId, UUID householdId) {
    return Optional.ofNullable(facts.get(new Key(profileId, householdId)));
  }
}
