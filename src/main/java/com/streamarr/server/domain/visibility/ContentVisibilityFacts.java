package com.streamarr.server.domain.visibility;

import com.streamarr.server.domain.auth.ProfileKind;
import lombok.Builder;

/** What the database holds about a Profile's Content Ceiling in one Household, not yet checked. */
@Builder
public record ContentVisibilityFacts(
    ProfileKind kind, Integer maximumAllowedRatingAge, String ratingRegion) {}
