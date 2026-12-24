package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("UnitTest")
@DisplayName("Live-list contract")
class LiveListContractTest {

  private static final Path CONTRACT = Path.of("contracts", "live-lists.json");
  private static final String PLACEMENTS = "continueWatching";

  static Stream<Named<JsonNode>> edgeCases() {
    return JsonMapper.shared()
        .readTree(CONTRACT)
        .path("edgeCases")
        .valueStream()
        .map(edgeCase -> Named.of(edgeCase.path("name").asString(), edgeCase));
  }

  /** GraphQL leaves null at the path of an error, or at the nearest nullable value above it. */
  @ParameterizedTest
  @MethodSource("edgeCases")
  @DisplayName("Should hold null where an error points when an edge case is delivered")
  void shouldHoldNullWhereAnErrorPointsWhenAnEdgeCaseIsDelivered(JsonNode edgeCase) {
    var placementErrors =
        edgeCase
            .path("errorPaths")
            .valueStream()
            .filter(path -> PLACEMENTS.equals(path.path(1).asString()));

    assertThat(placementErrors)
        .allSatisfy(path ->
            assertThat(valueAt(edgeCase.path("placements"), path).isNull())
                .as("the value at %s is null", path)
                .isTrue());
  }

  private static JsonNode valueAt(JsonNode placements, JsonNode errorPath) {
    var value = placements;
    for (var step : errorPath.valueStream().skip(2).toList()) {
      if (value.isNull()) {
        return value;
      }

      value = step.isNumber() ? value.path(step.asInt()) : value.path(step.asString());
    }

    return value;
  }
}
