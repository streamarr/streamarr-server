package com.streamarr.server.graphql.contract;

import static graphql.schema.FieldCoordinates.coordinates;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.GraphQLError;
import graphql.schema.DataFetcher;
import graphql.schema.GraphQLCodeRegistry;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.SchemaGenerator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("UnitTest")
class HomeFailureIsolationTest {
  private static final String HOME =
      """
      query Home {
        continueWatching(first: 12) {
          edges { node { ... on Movie { id } } }
        }
        libraries {
          id
          name
          items(first: 18, sort: { by: ADDED, direction: DESC }) {
            edges { node { ... on Movie { id } } }
          }
        }
      }
      """;
  private static final List<Map<String, String>> LIBRARIES =
      List.of(Map.of("id", "b", "name", "Classics"), Map.of("id", "a", "name", "Films"));
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static GraphQLSchema schema;

  @BeforeAll
  static void loadSchema() throws IOException {
    var sdl = new StringBuilder();
    try (var files = Files.newDirectoryStream(Path.of("src/main/resources/schema"), "*.graphqls")) {
      for (var file : files) {
        sdl.append(Files.readString(file)).append('\n');
      }
    }

    schema = SchemaGenerator.createdMockedSchema(sdl.toString());
  }

  @Test
  @DisplayName("Should keep ordered libraries and other shelves when one library's items fail")
  void shouldKeepOrderedLibrariesAndOtherShelvesWhenOneLibrarysItemsFail() {
    var result =
        home(
            _ -> shelf("cw1"),
            _ -> LIBRARIES,
            environment -> {
              Map<String, String> library = environment.getSource();
              if ("a".equals(library.get("id"))) {
                throw new QueryTimeoutException("Internal lookup details");
              }

              return shelf("b1");
            });

    assertThat(result.getErrors())
        .singleElement()
        .satisfies(
            error -> {
              assertThat(error.getPath()).containsExactly("libraries", 1, "items");
              assertThat(error.getMessage()).isEqualTo("The request could not be completed.");
              assertThat(error.getExtensions()).containsEntry("code", "INTERNAL");
            });
    assertThat(JSON.<JsonNode>valueToTree(result.getData()))
        .isEqualTo(
            JSON.readTree(
                """
                {
                  "continueWatching": {"edges": [{"node": {"id": "cw1"}}]},
                  "libraries": [
                    {"id": "b", "name": "Classics", "items": {"edges": [{"node": {"id": "b1"}}]}},
                    {"id": "a", "name": "Films", "items": null}
                  ]
                }
                """));
  }

  @Test
  @DisplayName("Should keep Continue Watching when the library list is refused")
  void shouldKeepContinueWatchingWhenTheLibraryListIsRefused() {
    var result =
        home(
            _ -> shelf("cw1"),
            _ -> {
              throw new AccessDeniedException("Not allowed.");
            },
            _ -> shelf("b1"));

    assertThat(result.getErrors())
        .singleElement()
        .satisfies(
            error -> {
              assertThat(error.getPath()).containsExactly("libraries");
              assertThat(error.getMessage()).isEqualTo("Not allowed.");
              assertThat(error.getExtensions()).containsEntry("code", "FORBIDDEN");
            });
    assertThat(result.<Map<String, Object>>getData())
        .containsEntry("continueWatching", shelf("cw1"))
        .containsEntry("libraries", null);
  }

  @Test
  @DisplayName("Should keep Recently added when Continue Watching fails")
  void shouldKeepRecentlyAddedWhenContinueWatchingFails() {
    var result =
        home(
            unavailable(),
            _ -> LIBRARIES,
            environment -> {
              Map<String, String> library = environment.getSource();
              return shelf(library.get("id") + "1");
            });

    assertThat(result.getErrors())
        .singleElement()
        .satisfies(error -> assertThat(error.getPath()).containsExactly("continueWatching"));
    assertThat(JSON.<JsonNode>valueToTree(result.getData()))
        .isEqualTo(
            JSON.readTree(
                """
                {
                  "continueWatching": null,
                  "libraries": [
                    {"id": "b", "name": "Classics", "items": {"edges": [{"node": {"id": "b1"}}]}},
                    {"id": "a", "name": "Films", "items": {"edges": [{"node": {"id": "a1"}}]}}
                  ]
                }
                """));
  }

  @Test
  @DisplayName("Should report both paths when both Home fields fail")
  void shouldReportBothPathsWhenBothHomeFieldsFail() {
    var result = home(unavailable(), unavailable(), unavailable());

    assertThat(result.getErrors())
        .extracting(GraphQLError::getPath)
        .containsExactlyInAnyOrder(List.of("continueWatching"), List.of("libraries"));
    assertThat(result.<Map<String, Object>>getData())
        .containsEntry("continueWatching", null)
        .containsEntry("libraries", null);
  }

  @Test
  @DisplayName("Should keep library names when several shelves fail together")
  void shouldKeepLibraryNamesWhenSeveralShelvesFailTogether() {
    var result = home(unavailable(), _ -> LIBRARIES, unavailable());

    assertThat(result.getErrors())
        .extracting(GraphQLError::getPath)
        .containsExactlyInAnyOrder(
            List.of("continueWatching"),
            List.of("libraries", 0, "items"),
            List.of("libraries", 1, "items"));
    assertThat(JSON.<JsonNode>valueToTree(result.getData()))
        .isEqualTo(
            JSON.readTree(
                """
                {
                  "continueWatching": null,
                  "libraries": [
                    {"id": "b", "name": "Classics", "items": null},
                    {"id": "a", "name": "Films", "items": null}
                  ]
                }
                """));
  }

  @Test
  @DisplayName("Should fail the list when a library has no ID")
  void shouldFailTheListWhenALibraryHasNoId() {
    var result = home(_ -> shelf("cw1"), _ -> List.of(Map.of("name", "Films")), _ -> shelf("a1"));

    assertThat(result.getErrors())
        .singleElement()
        .satisfies(error -> assertThat(error.getPath()).containsExactly("libraries", 0, "id"));
    assertThat(result.<Map<String, Object>>getData())
        .containsEntry("continueWatching", shelf("cw1"))
        .containsEntry("libraries", null);
  }

  @Test
  @DisplayName("Should return empty connections without errors when no shelf has titles")
  void shouldReturnEmptyConnectionsWithoutErrorsWhenNoShelfHasTitles() {
    var empty = Map.of("edges", List.of());
    var result = home(_ -> empty, _ -> List.of(LIBRARIES.getFirst()), _ -> empty);

    assertThat(result.getErrors()).isEmpty();
    assertThat(JSON.<JsonNode>valueToTree(result.getData()))
        .isEqualTo(
            JSON.readTree(
                """
                {
                  "continueWatching": {"edges": []},
                  "libraries": [{"id": "b", "name": "Classics", "items": {"edges": []}}]
                }
                """));
  }

  private static DataFetcher<?> unavailable() {
    return _ -> {
      throw new QueryTimeoutException("Internal lookup details");
    };
  }

  private static Map<String, ?> shelf(String id) {
    return Map.of("edges", List.of(Map.of("node", Map.of("id", id))));
  }

  private static ExecutionResult home(
      DataFetcher<?> continueWatching, DataFetcher<?> libraries, DataFetcher<?> items) {
    var registry =
        GraphQLCodeRegistry.newCodeRegistry(schema.getCodeRegistry())
            .dataFetcher(coordinates("Query", "continueWatching"), continueWatching)
            .dataFetcher(coordinates("Query", "libraries"), libraries)
            .dataFetcher(coordinates("Library", "items"), items)
            .typeResolver("ContinueWatchingMedia", _ -> schema.getObjectType("Movie"))
            .typeResolver("Media", _ -> schema.getObjectType("Movie"))
            .build();
    return GraphQL.newGraphQL(schema.transform(builder -> builder.codeRegistry(registry)))
        .defaultDataFetcherExceptionHandler(new StreamarrDataFetcherExceptionHandler())
        .build()
        .execute(HOME);
  }
}
