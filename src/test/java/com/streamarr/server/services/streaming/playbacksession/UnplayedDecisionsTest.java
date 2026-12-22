package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Unplayed Decisions Tests")
class UnplayedDecisionsTest {
  @Test
  @DisplayName("Should keep its positions when the set that it was created from changes")
  void shouldKeepItsPositionsWhenTheSetThatItWasCreatedFromChanges() {
    var positions = new HashSet<>(Set.of(1));
    var unplayed = new UnplayedDecisions(positions);

    positions.clear();

    assertThat(unplayed.contains(1)).isTrue();
  }

  @Test
  @DisplayName("Should refuse a negative position when it is created")
  void shouldRefuseANegativePositionWhenItIsCreated() {
    var positions = Set.of(-1);

    assertThatThrownBy(() -> new UnplayedDecisions(positions))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest(name = "from {0} to {1}")
  @CsvSource({"-1, 1", "-1, -1", "2, 1"})
  @DisplayName("Should refuse the decisions of a failed switch when their bounds are not valid")
  void shouldRefuseTheDecisionsOfAFailedSwitchWhenTheirBoundsAreNotValid(int first, int count) {
    var none = UnplayedDecisions.none();

    assertThatThrownBy(() -> none.withThoseSince(first, count))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("Should add no decision when the failed switch never started")
  void shouldAddNoDecisionWhenTheFailedSwitchNeverStarted() {
    var unplayed = UnplayedDecisions.none().withThoseSince(1, 2);

    assertThat(unplayed.withThoseSince(3, 3)).isEqualTo(unplayed);
  }
}
