package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.assertThat;

import graphql.language.AstPrinter;
import graphql.language.InputObjectTypeDefinition;
import graphql.language.InputValueDefinition;
import graphql.language.ObjectTypeDefinition;
import graphql.language.Type;
import graphql.schema.idl.TypeDefinitionRegistry;
import graphql.schema.idl.TypeInfo;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Report Schema Tests")
class PlaybackReportSchemaTest {

  private static final String INPUT = "Input";
  private static final TypeDefinitionRegistry SCHEMA = ServerSchema.load();

  @ParameterizedTest(name = "{0}")
  @MethodSource("inputsThatAReportStores")
  @DisplayName("Should show a ServerAdmin every field when a client sends it to be stored")
  void shouldShowAServerAdminEveryFieldWhenAClientSendsItToBeStored(String inputName) {
    var shownType = SCHEMA.getTypeOrNull(withoutInput(inputName), ObjectTypeDefinition.class);

    assertThat(shownType).as("the type that shows %s", inputName).isNotNull();
    assertThat(shownType.getFieldDefinitions())
        .extracting(field -> "%s: %s".formatted(field.getName(), shown(field.getType())))
        .containsExactlyInAnyOrderElementsOf(
            fieldsOf(inputName)
                .map(field ->
                    "%s: %s".formatted(field.getName(), withoutInput(shown(field.getType()))))
                .toList());
  }

  static List<String> inputsThatAReportStores() {
    return Stream.of("PlayerFiguresInput", "ClientCapabilityDeclarationInput")
        .flatMap(PlaybackReportSchemaTest::withNestedInputs)
        .distinct()
        .toList();
  }

  private static Stream<String> withNestedInputs(String inputName) {
    var nested =
        fieldsOf(inputName)
            .map(field -> TypeInfo.typeInfo(field.getType()).getName())
            .filter(name -> name.endsWith(INPUT))
            .flatMap(PlaybackReportSchemaTest::withNestedInputs);
    return Stream.concat(Stream.of(inputName), nested);
  }

  private static Stream<InputValueDefinition> fieldsOf(String inputName) {
    return SCHEMA
        .getTypeOrNull(inputName, InputObjectTypeDefinition.class)
        .getInputValueDefinitions()
        .stream();
  }

  private static String shown(Type<?> type) {
    return AstPrinter.printAst(type);
  }

  private static String withoutInput(String name) {
    return name.replace(INPUT, "");
  }
}
