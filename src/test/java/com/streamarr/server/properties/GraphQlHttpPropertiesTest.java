package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.util.unit.DataSize;

@Tag("UnitTest")
@DisplayName("GraphQL HTTP Properties Tests")
class GraphQlHttpPropertiesTest {

  private static final String LIMIT = "graphql.http.request-body-limit";

  // 2147483639 bytes is Integer.MAX_VALUE - 8, the longest array InputStream.readNBytes returns.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"1B", "64KB", "2147483639B"})
  @DisplayName(
      "Should bind the request body limit when it is positive and at most the longest body the"
          + " server can read")
  void shouldBindRequestBodyLimitWhenItIsPositiveAndAtMostLongestReadableBody(String limit) {
    assertThat(bind(Map.of(LIMIT, limit)).requestBodyLimit()).isEqualTo(DataSize.parse(limit));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"0", "-1KB", "2147483640B", "2GB", "3GB"})
  @DisplayName(
      "Should refuse to start when the request body limit is not positive or longer than the"
          + " server can read")
  void shouldRefuseToStartWhenRequestBodyLimitIsNotPositiveOrLongerThanReadableBody(String limit) {
    assertRefusesToStart(Map.of(LIMIT, limit));
  }

  @Test
  @DisplayName("Should refuse to start when the request body limit is missing")
  void shouldRefuseToStartWhenRequestBodyLimitIsMissing() {
    assertRefusesToStart(Map.of());
  }

  private static void assertRefusesToStart(Map<String, String> source) {
    assertThatThrownBy(() -> bind(source))
        .isInstanceOf(BindException.class)
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(LIMIT);
  }

  private static GraphQlHttpProperties bind(Map<String, String> source) {
    return new Binder(new MapConfigurationPropertySource(source))
        .bindOrCreate("graphql.http", GraphQlHttpProperties.class);
  }
}
