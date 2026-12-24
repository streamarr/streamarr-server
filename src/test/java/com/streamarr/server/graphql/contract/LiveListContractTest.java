package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.assertThat;

import graphql.schema.GraphQLFieldDefinition;
import graphql.schema.GraphQLFieldsContainer;
import graphql.schema.GraphQLList;
import graphql.schema.GraphQLNamedType;
import graphql.schema.GraphQLSchema;
import graphql.schema.GraphQLType;
import graphql.schema.GraphQLTypeUtil;
import graphql.schema.GraphQLUnionType;
import graphql.schema.idl.UnExecutableSchemaGenerator;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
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
  private static final GraphQLSchema SCHEMA =
      UnExecutableSchemaGenerator.makeUnExecutableSchema(ServerSchema.load());
  private static final String PLACEMENTS = "continueWatching";

  private record PlacementError(JsonNode placements, JsonNode path) {}

  static Stream<Named<JsonNode>> placements() {
    return edgeCases()
        .flatMap(edgeCase ->
            edgeCase
                .path("placements")
                .valueStream()
                .filter(placement -> !placement.isNull())
                .map(placement -> Named.of(edgeCase.path("name").asString(), placement)));
  }

  static Stream<Named<PlacementError>> placementErrors() {
    return edgeCases().flatMap(LiveListContractTest::placementErrorsOf);
  }

  private static Stream<JsonNode> edgeCases() {
    return JsonMapper.shared().readTree(CONTRACT).path("edgeCases").valueStream();
  }

  private static Stream<Named<PlacementError>> placementErrorsOf(JsonNode edgeCase) {
    return edgeCase
        .path("errorPaths")
        .valueStream()
        .filter(path -> PLACEMENTS.equals(path.path(1).asString()))
        .map(path ->
            Named.of(
                edgeCase.path("name").asString(),
                new PlacementError(edgeCase.path("placements"), path)));
  }

  @ParameterizedTest
  @MethodSource("placements")
  @DisplayName("Should send only a type and fields of the schema when an edge case places an item")
  void shouldSendOnlyATypeAndFieldsOfTheSchemaWhenAnEdgeCasePlacesAnItem(JsonNode placement) {
    var type = placement.path("__typename").asString();
    var placements = (GraphQLUnionType) SCHEMA.getType("ContinueWatchingPlacement");

    assertThat(placements.getTypes()).extracting(GraphQLNamedType::getName).contains(type);
    assertThat(placement.propertyNames())
        .isSubsetOf(
            Stream.concat(
                    Stream.of("__typename"),
                    SCHEMA.getObjectType(type).getFieldDefinitions().stream()
                        .map(GraphQLFieldDefinition::getName))
                .toList());
  }

  @ParameterizedTest
  @MethodSource("placementErrors")
  @DisplayName("Should hold null where GraphQL puts it when an edge case fails to place an item")
  void shouldHoldNullWhereGraphQlPutsItWhenAnEdgeCaseFailsToPlaceAnItem(PlacementError error) {
    var nullPath = nullPath(error.path());

    var value = error.placements();
    for (var step : nullPath) {
      value = step.isNumber() ? value.path(step.asInt()) : value.path(step.asString());
    }

    assertThat(value.isNull()).as("the value at %s is null", nullPath).isTrue();
  }

  /**
   * The path within the placements of the null that an error leaves. The null is at the error, or
   * at the nearest value above it that can be null.
   */
  private static List<JsonNode> nullPath(JsonNode errorPath) {
    var steps = errorPath.valueStream().skip(1).toList();
    GraphQLType type = SCHEMA.getObjectType("WatchStateChange");
    var nullDepth = 0;
    for (var depth = 1; depth <= steps.size(); depth++) {
      type = typeAt(type, steps.get(depth - 1));
      if (GraphQLTypeUtil.isNullable(type)) {
        nullDepth = depth;
      }
    }

    return steps.subList(1, nullDepth);
  }

  private static GraphQLType typeAt(GraphQLType parent, JsonNode step) {
    var type = GraphQLTypeUtil.unwrapNonNull(parent);
    if (step.isNumber()) {
      return ((GraphQLList) type).getWrappedType();
    }

    var candidates = type instanceof GraphQLUnionType union ? union.getTypes() : List.of(type);
    return candidates.stream()
        .map(GraphQLFieldsContainer.class::cast)
        .map(candidate -> candidate.getFieldDefinition(step.asString()))
        .filter(Objects::nonNull)
        .findFirst()
        .orElseThrow()
        .getType();
  }
}
