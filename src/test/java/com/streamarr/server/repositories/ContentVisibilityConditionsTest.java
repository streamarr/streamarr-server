package com.streamarr.server.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.jooq.impl.DSL.falseCondition;

import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Content Visibility Conditions Tests")
class ContentVisibilityConditionsTest {

  @Test
  @DisplayName("Should match no title when the policy shows no certification")
  void shouldMatchNoTitleWhenPolicyShowsNoCertification() {
    var belowEveryRating = new RatingCeiling(-1, "US");

    assertThat(ContentVisibilityConditions.showsMovie(belowEveryRating))
        .isEqualTo(falseCondition());
    assertThat(ContentVisibilityConditions.showsSeries(belowEveryRating))
        .isEqualTo(falseCondition());
  }
}
