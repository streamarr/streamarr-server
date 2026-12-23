package com.streamarr.server.services.streaming.events;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent.CopiedStreamsWithoutSamplesEventBuilder;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Copied Streams Without Samples Event Tests")
class CopiedStreamsWithoutSamplesEventTest {

  static Stream<Arguments> eventsMissingAComponent() {
    return Stream.of(
        Arguments.of(
            "registration",
            CopiedStreamsWithoutSamplesEvent.builder()
                .jobAttemptId(UUID.randomUUID())
                .variantLabel("720p")
                .streamIndexes(Set.of(2))),
        Arguments.of(
            "jobAttemptId",
            CopiedStreamsWithoutSamplesEvent.builder()
                .registration(reg(UUID.randomUUID()))
                .variantLabel("720p")
                .streamIndexes(Set.of(2))),
        Arguments.of(
            "variantLabel",
            CopiedStreamsWithoutSamplesEvent.builder()
                .registration(reg(UUID.randomUUID()))
                .jobAttemptId(UUID.randomUUID())
                .streamIndexes(Set.of(2))),
        Arguments.of(
            "streamIndexes",
            CopiedStreamsWithoutSamplesEvent.builder()
                .registration(reg(UUID.randomUUID()))
                .jobAttemptId(UUID.randomUUID())
                .variantLabel("720p")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("eventsMissingAComponent")
  @DisplayName("Should refuse an event when it misses a required component")
  void shouldRefuseAnEventWhenItMissesARequiredComponent(
      String component, CopiedStreamsWithoutSamplesEventBuilder event) {
    assertThatNullPointerException().isThrownBy(event::build).withMessageContaining(component);
  }
}
