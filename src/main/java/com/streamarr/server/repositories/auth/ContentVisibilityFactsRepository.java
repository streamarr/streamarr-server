package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.visibility.ContentVisibilityFacts;
import java.util.Optional;
import java.util.UUID;

public interface ContentVisibilityFactsRepository {

  /** Reads the committed facts; empty when the Profile or the Household does not exist. */
  Optional<ContentVisibilityFacts> findByProfileIdAndHouseholdId(UUID profileId, UUID householdId);
}
