package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.Presence;
import graphql.language.EnumTypeDefinition;
import graphql.language.EnumValueDefinition;
import graphql.schema.idl.TypeDefinitionRegistry;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CompoundElement;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** GraphQL fails a field whose enum value the schema does not list. */
@Tag("UnitTest")
@DisplayName("Enum Contract Tests")
class EnumContractTest {

  private static final Path GRAPHQL_CLASSES =
      Path.of("target/classes/com/streamarr/server/graphql");
  private static final TypeDefinitionRegistry SCHEMA = ServerSchema.load();

  /** The schema's name for an enum, where it differs from the Java name. */
  private static final Map<Class<?>, String> SCHEMA_NAMES =
      Map.of(Presence.class, "MetadataPresence");

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumsSentByName")
  @DisplayName("Should list every value of an enum when a GraphQL DTO sends the enum by name")
  void shouldListEveryValueOfAnEnumWhenAGraphQlDtoSendsTheEnumByName(Class<?> sent) {
    var schemaName = SCHEMA_NAMES.getOrDefault(sent, sent.getSimpleName());

    assertThat(schemaValuesOf(schemaName))
        .as("values of the GraphQL enum %s", schemaName)
        .containsAll(namesOf(sent));
  }

  @Test
  @DisplayName("Should find the enum when a DTO calls name or passes Enum::name")
  void shouldFindTheEnumWhenADtoCallsNameOrPassesEnumName() throws IOException {
    // VideoFormatDetailsDto calls name() on the compatible base and passes Enum::name for rewrites.
    assertThat(enumsSentByName()).contains(CompatibleBase.class, BitstreamRewrite.class);
  }

  static Stream<Class<?>> enumsSentByName() throws IOException {
    try (var files = Files.walk(GRAPHQL_CLASSES)) {
      return files
          .filter(file -> file.toString().endsWith(".class"))
          .flatMap(EnumContractTest::instructionsOf)
          .flatMap(EnumContractTest::receiverOfName)
          .filter(receiver -> receiver.packageName().startsWith("com.streamarr.server"))
          .distinct()
          .<Class<?>>map(EnumContractTest::load)
          .filter(Class::isEnum)
          .sorted(Comparator.comparing(Class::getName))
          .toList()
          .stream();
    }
  }

  private static Stream<CodeElement> instructionsOf(Path file) {
    try {
      return ClassFile.of().parse(file).methods().stream()
          .flatMap(method -> method.code().stream())
          .flatMap(CompoundElement::elementStream);
    } catch (IOException e) {
      throw new IllegalStateException("class file is unreadable: " + file, e);
    }
  }

  // A call names the enum as the method's owner. Enum::name names it only as the parameter that
  // the compiler gave the function, the third bootstrap argument of a method reference.
  private static Stream<ClassDesc> receiverOfName(CodeElement instruction) {
    return switch (instruction) {
      case InvokeInstruction call when call.name().equalsString("name") ->
          Stream.of(call.owner().asSymbol());
      case InvokeDynamicInstruction reference
          when reference.bootstrapArgs().size() == 3
              && reference.bootstrapArgs().get(1) instanceof DirectMethodHandleDesc method
              && method.methodName().equals("name")
              && reference.bootstrapArgs().get(2) instanceof MethodTypeDesc function ->
          function.parameterList().stream();
      default -> Stream.empty();
    };
  }

  private static Class<?> load(ClassDesc type) {
    try {
      return Class.forName(type.packageName() + "." + type.displayName());
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("class is missing: " + type, e);
    }
  }

  private static List<String> schemaValuesOf(String schemaName) {
    return SCHEMA
        .getType(schemaName, EnumTypeDefinition.class)
        .orElseThrow(() -> new AssertionError("the schema has no enum " + schemaName))
        .getEnumValueDefinitions()
        .stream()
        .map(EnumValueDefinition::getName)
        .toList();
  }

  private static List<String> namesOf(Class<?> sent) {
    return Arrays.stream(sent.getEnumConstants()).map(value -> ((Enum<?>) value).name()).toList();
  }
}
