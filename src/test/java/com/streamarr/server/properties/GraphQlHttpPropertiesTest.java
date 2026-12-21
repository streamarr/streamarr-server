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

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"1B", "64KB", "2147483647B"})
  @DisplayName("Should bind the request body limit when it is positive and below 2GB")
  void shouldBindRequestBodyLimitWhenItIsPositiveAndBelow2Gb(String limit) {
    assertThat(bind(Map.of(LIMIT, limit)).requestBodyLimit()).isEqualTo(DataSize.parse(limit));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"0", "-1KB"})
  @DisplayName("Should refuse to start when the request body limit is not positive")
  void shouldRefuseToStartWhenRequestBodyLimitIsNotPositive(String limit) {
    assertThatThrownBy(() -> bind(Map.of(LIMIT, limit)))
        .isInstanceOf(BindException.class)
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(LIMIT);
  }

  @Test
  @DisplayName("Should refuse to start when the request body limit is 2GB")
  void shouldRefuseToStartWhenRequestBodyLimitIs2Gb() {
    assertThatThrownBy(() -> bind(Map.of(LIMIT, "2GB")))
        .isInstanceOf(BindException.class)
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(LIMIT);
  }

  @Test
  @DisplayName("Should refuse to start when the request body limit is missing")
  void shouldRefuseToStartWhenRequestBodyLimitIsMissing() {
    assertThatThrownBy(() -> bind(Map.of()))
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
