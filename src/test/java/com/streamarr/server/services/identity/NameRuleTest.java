package com.streamarr.server.services.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;

@Tag("UnitTest")
@DisplayName("Name Rule Tests")
class NameRuleTest {

  private static final String ONE_CHARACTER_IN_TWO_CODE_UNITS = "\uD83E\uDD8A";

  @ParameterizedTest
  @MethodSource("namesOfAtMost100Characters")
  @DisplayName("Should accept a name when it has at most 100 characters")
  void shouldAcceptANameWhenItHasAtMost100Characters(String name) {
    assertThat(NameRule.accepts(name)).isTrue();
  }

  private static Stream<String> namesOfAtMost100Characters() {
    return Stream.of(
        "K",
        "K".repeat(100),
        ONE_CHARACTER_IN_TWO_CODE_UNITS.repeat(100),
        " ".repeat(50) + "K".repeat(100) + " ".repeat(50));
  }

  @ParameterizedTest
  @NullSource
  @MethodSource("namesNobodyMayGive")
  @DisplayName("Should refuse a name when it is missing, blank or longer than 100 characters")
  void shouldRefuseANameWhenItIsMissingBlankOrLongerThan100Characters(String name) {
    assertThat(NameRule.accepts(name)).isFalse();
  }

  private static Stream<String> namesNobodyMayGive() {
    return Stream.of(
        "", " ", "K".repeat(101), ONE_CHARACTER_IN_TWO_CODE_UNITS.repeat(101), "K K".repeat(34));
  }
}
