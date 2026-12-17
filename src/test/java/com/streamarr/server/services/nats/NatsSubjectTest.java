package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("NATS Subject Tests")
class NatsSubjectTest {

  @Test
  @DisplayName("Should give each subject its own pattern when the subjects are defined")
  void shouldGiveEachSubjectItsOwnPatternWhenTheSubjectsAreDefined() {
    var patterns =
        Arrays.stream(NatsSubject.class.getFields())
            .filter(field -> Modifier.isStatic(field.getModifiers()))
            .filter(field -> field.getType() == NatsSubject.class)
            .map(NatsSubjectTest::subject)
            .map(NatsSubject::name)
            .toList();

    assertThat(patterns).isNotEmpty().doesNotHaveDuplicates();
  }

  private static NatsSubject<?> subject(Field field) {
    try {
      return (NatsSubject<?>) field.get(null);
    } catch (IllegalAccessException e) {
      throw new AssertionError("Could not read the subject " + field.getName(), e);
    }
  }
}
