package com.streamarr.server.services.authorization;

import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.visibility.ContentVisibilityFacts;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.HideEverything;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;

/** Makes the policy of a Profile from what the database holds, and fails closed (ADR 0015). */
final class ContentVisibilityRule {

  private ContentVisibilityRule() {}

  static ContentVisibilityPolicy policyOf(ContentVisibilityFacts facts) {
    var ceiling = facts.maximumAllowedRatingAge();
    if (!Profile.isRestricted(facts.kind(), ceiling)) {
      return new Unrestricted();
    }

    if (ceiling == null || ceiling < 0) {
      return new HideEverything();
    }

    if (facts.ratingRegion() == null || facts.ratingRegion().isBlank()) {
      return new HideEverything();
    }

    return new RatingCeiling(ceiling, facts.ratingRegion());
  }
}
