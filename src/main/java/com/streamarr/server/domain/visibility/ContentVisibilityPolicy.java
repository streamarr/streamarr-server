package com.streamarr.server.domain.visibility;

import com.streamarr.server.domain.media.ContentRating;
import java.util.Collection;
import java.util.List;
import lombok.NonNull;

/** Which titles a Profile sees (ADR 0015). Only the authorization facade makes one. */
public sealed interface ContentVisibilityPolicy {

  /** Whether the Profile sees a title that carries these certifications, or none. */
  boolean shows(Collection<ContentRating> certifications);

  /** The Profile has no Content Ceiling. */
  record Unrestricted() implements ContentVisibilityPolicy {

    @Override
    public boolean shows(Collection<ContentRating> certifications) {
      return true;
    }
  }

  /** The Profile sees titles rated up to an age, by the rating region of its Household. */
  record RatingCeiling(int maximumAge, @NonNull String ratingRegion)
      implements ContentVisibilityPolicy {

    @Override
    public boolean shows(Collection<ContentRating> certifications) {
      var age = CertificationAges.resolve(certifications, ratingRegion);
      return age.isPresent() && age.getAsInt() <= maximumAge;
    }

    /** Every certification that shows a title when the title carries only that one. */
    public List<ContentRating> shownCertifications() {
      return CertificationAges.knownCertifications().stream()
          .filter(certification -> shows(List.of(certification)))
          .toList();
    }
  }

  /** The stored policy of a restricted Profile is empty or malformed. */
  record HideEverything() implements ContentVisibilityPolicy {

    @Override
    public boolean shows(Collection<ContentRating> certifications) {
      return false;
    }
  }
}
