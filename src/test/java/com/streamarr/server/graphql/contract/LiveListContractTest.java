package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;

import graphql.language.AstPrinter;
import graphql.language.FieldDefinition;
import graphql.language.ObjectTypeDefinition;
import graphql.language.Type;
import graphql.language.UnionTypeDefinition;
import graphql.schema.idl.TypeDefinitionRegistry;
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
  private static final TypeDefinitionRegistry SCHEMA = ServerSchema.load();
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
    var fields = SCHEMA.getType(type, ObjectTypeDefinition.class).orElseThrow();

    assertThat(SCHEMA.getType("ContinueWatchingPlacement", UnionTypeDefinition.class).orElseThrow())
        .extracting(UnionTypeDefinition::getMemberTypes, as(list(Type.class)))
        .extracting(AstPrinter::printAst)
        .contains(type);
    assertThat(placement.propertyNames())
        .isSubsetOf(
            Stream.concat(
                    Stream.of("__typename"),
                    fields.getFieldDefinitions().stream().map(FieldDefinition::getName))
                .toList());
  }

  /** GraphQL leaves null at the path of an error, or at the nearest nullable value above it. */
  @ParameterizedTest
  @MethodSource("placementErrors")
  @DisplayName("Should hold null where the error points when an edge case fails to place an item")
  void shouldHoldNullWhereTheErrorPointsWhenAnEdgeCaseFailsToPlaceAnItem(PlacementError error) {
    assertThat(valueAt(error.placements(), error.path()).isNull())
        .as("the value at %s is null", error.path())
        .isTrue();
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
