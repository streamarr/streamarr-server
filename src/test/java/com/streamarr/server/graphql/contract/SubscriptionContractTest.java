package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.assertThat;

import graphql.language.AstPrinter;
import graphql.language.Description;
import graphql.language.FieldDefinition;
import graphql.language.NonNullType;
import graphql.language.ObjectTypeDefinition;
import graphql.language.TypeName;
import graphql.language.UnionTypeDefinition;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/** The subscription schema contract from ADR 0042. */
@Tag("UnitTest")
@DisplayName("Subscription Contract Tests")
class SubscriptionContractTest {

  private static final TypeDefinitionRegistry SCHEMA = loadSchema();
  private static final List<String> SERVER_ADMIN_FIELDS =
      List.of("libraryStatusChanged", "activeStreamsChanged");
  private static final List<String> PLAYBACK_FIELDS =
      List.of("playbackSessionChanged", "playbackSubtitleExtractionFinished");

  @ParameterizedTest
  @MethodSource("playbackFields")
  @DisplayName("Should return the playback session when subscribing by playback session id")
  void shouldReturnThePlaybackSessionWhenSubscribingByPlaybackSessionId(String field) {
    var change = subscriptionField(field);
    assertThat(AstPrinter.printAst(change.getType())).isEqualTo("PlaybackSession");
    assertThat(change.getInputValueDefinitions())
        .extracting(input -> input.getName() + ": " + AstPrinter.printAst(input.getType()))
        .containsExactly("playbackSessionId: ID!");
  }

  @Test
  @DisplayName("Should name the transport and recovery when the Subscription type is documented")
  void shouldNameTransportAndRecoveryWhenSubscriptionTypeIsDocumented() {
    assertThat(descriptionOf(objectType("Subscription")))
        .contains("graphql-transport-ws")
        .contains("libraries")
        .contains("PROFILE_REQUIRED")
        .contains("AUTHENTICATION_REQUIRED")
        .contains("SUBSCRIPTION_OVERFLOW");
  }

  @Test
  @DisplayName(
      "Should say that the server may have missed changes when SUBSCRIPTION_OVERFLOW is"
          + " documented")
  void shouldSayThatTheServerMayHaveMissedChangesWhenSubscriptionOverflowIsDocumented() {
    assertThat(descriptionOf(objectType("Subscription")))
        .containsPattern(
            "SUBSCRIPTION_OVERFLOW when [^,]+,\\s+or when the\\s+server may have missed changes");
  }

  @Test
  @DisplayName("Should check extension fields when enforcing the subscription contract")
  void shouldCheckExtensionFieldsWhenEnforcingSubscriptionContract() {
    assertThat(subscriptionFields())
        .extracting(FieldDefinition::getName)
        .contains(
            "libraryItemAdded",
            "libraryItemUpdated",
            "libraryItemRemoved",
            "libraryItemCountChanged");
  }

  @ParameterizedTest
  @MethodSource("serverAdminFields")
  @DisplayName("Should require a ServerAdmin when a ServerAdmin's subscription field is documented")
  void shouldRequireServerAdminWhenAServerAdminsSubscriptionFieldIsDocumented(String field) {
    assertThat(descriptionOf(subscriptionField(field)))
        .contains("ServerAdmin")
        .doesNotContain("ViewProfileActivity");
  }

  static Stream<String> serverAdminFields() {
    return SERVER_ADMIN_FIELDS.stream();
  }

  @ParameterizedTest
  @MethodSource("playbackFields")
  @DisplayName(
      "Should require a selected Profile that may play when a playback subscription field is"
          + " documented")
  void shouldRequireASelectedProfileThatMayPlayWhenAPlaybackSubscriptionFieldIsDocumented(
      String field) {
    assertThat(descriptionOf(subscriptionField(field)))
        .contains("selected Profile that may play")
        .contains("AUTHENTICATION_REQUIRED")
        .doesNotContain("ServerAdmin", "ViewProfileActivity");
  }

  static Stream<String> playbackFields() {
    return PLAYBACK_FIELDS.stream();
  }

  @Test
  @DisplayName(
      "Should require a selected Profile and ViewProfileActivity when each other subscription field is documented")
  void
      shouldRequireSelectedProfileAndViewProfileActivityWhenEachOtherSubscriptionFieldIsDocumented() {
    assertThat(subscriptionFields())
        .filteredOn(field -> !SERVER_ADMIN_FIELDS.contains(field.getName()))
        .filteredOn(field -> !PLAYBACK_FIELDS.contains(field.getName()))
        .isNotEmpty()
        .allSatisfy(field ->
            assertThat(descriptionOf(field))
                .contains("selected Profile")
                .contains("ViewProfileActivity")
                .doesNotContain("ServerAdmin"));
  }

  @Test
  @DisplayName(
      "Should name the selected Profile and its permission when the watch-state field is documented")
  void shouldNameSelectedProfileAndItsPermissionWhenWatchStateFieldIsDocumented() {
    assertThat(descriptionOf(subscriptionField("watchStateChanged")))
        .contains("selected Profile")
        .contains("ViewProfileActivity")
        .contains("continueWatching")
        .contains("RemovedFromList");
  }

  @Test
  @DisplayName(
      "Should deliver a non-null list of nullable items when a watch-state change is delivered")
  void shouldDeliverNonNullListOfNullableItemsWhenWatchStateChangeIsDelivered() {
    assertThat(objectType("WatchStateChange").getFieldDefinitions())
        .extracting(field -> field.getName() + ": " + AstPrinter.printAst(field.getType()))
        .containsExactly(
            "items: [WatchStateItem]!", "continueWatching: [ContinueWatchingPlacement]");
  }

  @Test
  @DisplayName("Should declare a nullable type when any subscription field is defined")
  void shouldDeclareNullableTypeWhenAnySubscriptionFieldIsDefined() {
    assertThat(subscriptionFields())
        .isNotEmpty()
        .allSatisfy(field -> assertThat(field.getType()).isNotInstanceOf(NonNullType.class));
  }

  @Test
  @DisplayName("Should identify the removed library by its id alone")
  void shouldIdentifyRemovedLibraryByItsIdAlone() {
    var removedLibrary = objectType("RemovedLibrary");

    assertThat(removedLibrary.getFieldDefinitions())
        .singleElement()
        .satisfies(field -> {
          assertThat(field.getName()).isEqualTo("libraryId");
          assertThat(field.getType())
              .isInstanceOfSatisfying(
                  NonNullType.class,
                  nonNull -> assertThat(((TypeName) nonNull.getType()).getName()).isEqualTo("ID"));
        });
  }

  @Test
  @DisplayName("Should expose Continue Watching membership on edges instead of media nodes")
  void shouldExposeContinueWatchingMembershipOnEdgesInsteadOfMediaNodes() {
    for (var type : List.of("Movie", "Episode")) {
      assertThat(objectType(type).getFieldDefinitions())
          .extracting(FieldDefinition::getName)
          .doesNotContain("continueWatchingPosition");
    }

    assertThat(SCHEMA.getType("ContinueWatchingPosition")).isEmpty();
  }

  @ParameterizedTest(name = "Should let {0} be only {1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          ActiveStreamChange        | ActiveStream, EndedActiveStream
          ContinueWatchingPlacement | ContinueWatchingEdge, RemovedFromList
          LibraryItemPlacement      | MediaEdge, RemovedFromList
          RecentlyAddedPlacement    | RecentlyAddedEdge, RemovedFromList
          """)
  @DisplayName("Should give a removal its own type when a change can remove an item")
  void shouldGiveARemovalItsOwnTypeWhenAChangeCanRemoveAnItem(String union, String members) {
    assertThat(unionType(union).getMemberTypes())
        .extracting(AstPrinter::printAst)
        .containsExactly(members.split(", "));
  }

  @ParameterizedTest(name = "Should name what is gone by {1} in {0}")
  @CsvSource({"EndedActiveStream, playbackSessionId", "RemovedFromList, nodeId"})
  @DisplayName("Should name what is gone by its id alone when a change removes an item")
  void shouldNameWhatIsGoneByItsIdAloneWhenAChangeRemovesAnItem(String type, String id) {
    assertThat(objectType(type).getFieldDefinitions())
        .extracting(field -> field.getName() + ": " + AstPrinter.printAst(field.getType()))
        .containsExactly(id + ": ID!");
  }

  @ParameterizedTest(name = "Should place the item of a {0} with {1}")
  @CsvSource({
    "LibraryItemChange, LibraryItemPlacement",
    "RecentlyAddedMediaChange, RecentlyAddedPlacement"
  })
  @DisplayName("Should leave null for a failed read when a change places an item")
  void shouldLeaveNullForAFailedReadWhenAChangePlacesAnItem(String change, String placement) {
    assertThat(objectType(change).getFieldDefinitions())
        .filteredOn(field -> field.getName().equals("placement"))
        .singleElement()
        .satisfies(field -> {
          assertThat(AstPrinter.printAst(field.getType())).isEqualTo(placement);
          assertThat(descriptionOf(field)).contains("Null only when");
        });
  }

  private static List<FieldDefinition> subscriptionFields() {
    return Stream.concat(
            objectType("Subscription").getFieldDefinitions().stream(),
            SCHEMA.objectTypeExtensions().getOrDefault("Subscription", List.of()).stream()
                .flatMap(extension -> extension.getFieldDefinitions().stream()))
        .toList();
  }

  private static FieldDefinition subscriptionField(String name) {
    return subscriptionFields().stream()
        .filter(field -> field.getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " is not a subscription field"));
  }

  private static ObjectTypeDefinition objectType(String name) {
    return SCHEMA
        .getType(name, ObjectTypeDefinition.class)
        .orElseThrow(() -> new AssertionError(name + " is not in the schema"));
  }

  private static UnionTypeDefinition unionType(String name) {
    return SCHEMA
        .getType(name, UnionTypeDefinition.class)
        .orElseThrow(() -> new AssertionError(name + " is not a union in the schema"));
  }

  private static String descriptionOf(ObjectTypeDefinition type) {
    return textOf(type.getDescription());
  }

  private static String descriptionOf(FieldDefinition field) {
    return textOf(field.getDescription());
  }

  private static String textOf(Description description) {
    assertThat(description).as("a description").isNotNull();
    return description.getContent();
  }

  private static TypeDefinitionRegistry loadSchema() {
    var registry = new TypeDefinitionRegistry();
    var parser = new SchemaParser();
    try (Stream<Path> files = Files.list(Path.of("src/main/resources/schema"))) {
      files
          .filter(file -> file.toString().endsWith(".graphqls"))
          .sorted()
          .forEach(file -> registry.merge(parser.parse(read(file))));
    } catch (IOException e) {
      throw new IllegalStateException("schema directory is unreadable", e);
    }

    return registry;
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new IllegalStateException("schema file is unreadable: " + file, e);
    }
  }
}
