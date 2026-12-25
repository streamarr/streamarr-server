package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.tables.Household.HOUSEHOLD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;

import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.visibility.ContentVisibilityFacts;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class JooqContentVisibilityFactsRepository implements ContentVisibilityFactsRepository {

  private final DSLContext dsl;

  @Override
  public Optional<ContentVisibilityFacts> findByProfileIdAndHouseholdId(
      UUID profileId, UUID householdId) {
    return dsl.select(
            PROFILE.KIND, PROFILE.MAXIMUM_ALLOWED_RATING_AGE, HOUSEHOLD.DEFAULT_RATING_REGION)
        .from(PROFILE)
        .join(HOUSEHOLD)
        .on(HOUSEHOLD.ID.eq(householdId))
        .where(PROFILE.ID.eq(profileId))
        .fetchOptional(row ->
            ContentVisibilityFacts.builder()
                .kind(ProfileKind.valueOf(row.value1().name()))
                .maximumAllowedRatingAge(row.value2())
                .ratingRegion(row.value3())
                .build());
  }
}
