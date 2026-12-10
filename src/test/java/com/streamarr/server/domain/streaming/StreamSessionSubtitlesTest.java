package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Subtitles Tests")
class StreamSessionSubtitlesTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("subtitlesWithoutAList")
  @DisplayName("Should refuse the subtitles when they are given no fonts or PGS documents")
  void shouldRefuseTheSubtitlesWhenTheyAreGivenNoFontsOrPgsDocuments(
      ThrowingCallable construction, String parameter) {
    assertThatNullPointerException()
        .isThrownBy(construction)
        .withMessage(parameter + " is marked non-null but is null");
  }

  static Stream<Arguments> subtitlesWithoutAList() {
    return Stream.of(
        arguments(
            named(
                "no fonts",
                (ThrowingCallable)
                    () -> new StreamSessionSubtitles(Optional.empty(), List.of(), null, List.of())),
            "fonts"),
        arguments(
            named(
                "no PGS documents",
                (ThrowingCallable)
                    () -> new StreamSessionSubtitles(Optional.empty(), List.of(), List.of(), null)),
            "pgsDocuments"),
        arguments(
            named(
                "no PGS documents for the same attempt",
                (ThrowingCallable) () -> StreamSessionSubtitles.none().withPgsDocuments(null)),
            "pgsDocuments"));
  }
}
