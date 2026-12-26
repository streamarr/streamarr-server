package com.streamarr.server.graphql.contract;

import static org.assertj.core.api.Assertions.assertThat;

import graphql.language.AstPrinter;
import graphql.language.Description;
import graphql.language.FieldDefinition;
import graphql.language.ListType;
import graphql.language.NonNullType;
import graphql.language.ObjectTypeDefinition;
import graphql.language.Type;
import graphql.language.TypeName;
import graphql.language.UnionTypeDefinition;
import graphql.schema.idl.TypeDefinitionRegistry;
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

  private static final TypeDefinitionRegistry SCHEMA = ServerSchema.load();
  private static final List<String> SERVER_ADMIN_FIELDS =
      List.of("libraryStatusChanged", "activeStreamsChanged");
  private static final String SHARE_FIELD = "profileShareChanged";
  private static final String NOTIFICATIONS_FIELD = "notificationsChanged";
  private static final List<String> MANAGER_LIST_FIELDS =
      List.of("profileManagerChanged", "managerInvitationChanged");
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
      "Should name the share queries and refuse device-bound sessions when the share field is"
          + " documented")
  void shouldNameTheShareQueriesAndRefuseDeviceBoundSessionsWhenTheShareFieldIsDocumented() {
    assertThat(descriptionOf(subscriptionField(SHARE_FIELD)))
        .contains("householdShares")
        .contains("profileShares")
        .contains("device-bound session")
        .contains("FORBIDDEN")
        .contains("as it delivers it")
        .doesNotContain("ViewProfileActivity");
  }

  @ParameterizedTest(name = "{0} follows {1}")
  @CsvSource({
    "profileManagerChanged, profileManagers, node.accountId",
    "managerInvitationChanged, pendingManagerInvitationsForProfile, expiresAt"
  })
  @DisplayName(
      "Should name the query, who may read it and the Profile when a managers' list field is"
          + " documented")
  void shouldNameTheQueryWhoMayReadItAndTheProfileWhenAManagersListFieldIsDocumented(
      String field, String query, String detail) {
    var subscription = subscriptionField(field);
    assertThat(descriptionOf(subscription))
        .contains("The same access as " + query)
        .contains("ServerAdmins")
        .contains("FORBIDDEN")
        .contains("decides again before it delivers each change")
        .contains("subscribe first, then query " + query)
        .contains(detail)
        .doesNotContain("ViewProfileActivity");
    assertThat(subscription.getInputValueDefinitions())
        .extracting(input -> input.getName() + ": " + AstPrinter.printAst(input.getType()))
        .containsExactly("profileId: ID!");
  }

  @Test
  @DisplayName(
      "Should take the Account from the socket's token and the reads of notifications when the"
          + " Notifications field is documented")
  void shouldTakeTheAccountFromTheSocketsTokenWhenTheNotificationsFieldIsDocumented() {
    assertThat(descriptionOf(subscriptionField(NOTIFICATIONS_FIELD)))
        .contains("access token that opened the socket")
        .contains("The same access as notifications")
        .doesNotContain("ViewProfileActivity");
  }

  @Test
  @DisplayName(
      "Should say that a disabled Account ends the operation at a change when the Notifications"
          + " field is documented")
  void shouldSayThatADisabledAccountEndsTheOperationWhenTheNotificationsFieldIsDocumented() {
    assertThat(descriptionOf(subscriptionField(NOTIFICATIONS_FIELD)))
        .contains("decided when the field opens and again before each change")
        .contains("an Account that is disabled by then gets FORBIDDEN, and the operation ends");
  }

  @Test
  @DisplayName(
      "Should deliver a nullable list of nullable placements when a Notifications change is"
          + " delivered")
  void shouldDeliverANullableListOfNullablePlacementsWhenANotificationsChangeIsDelivered() {
    assertThat(objectType("NotificationsChange").getFieldDefinitions())
        .extracting(field -> field.getName() + ": " + AstPrinter.printAst(field.getType()))
        .containsExactly("notifications: [NotificationPlacement]", "unreadNotificationCount: Int");
  }

  @Test
  @DisplayName(
      "Should require a selected Profile and ViewProfileActivity when each other subscription field is documented")
  void
      shouldRequireSelectedProfileAndViewProfileActivityWhenEachOtherSubscriptionFieldIsDocumented() {
    assertThat(subscriptionFields())
        .filteredOn(field -> !SERVER_ADMIN_FIELDS.contains(field.getName()))
        .filteredOn(field -> !PLAYBACK_FIELDS.contains(field.getName()))
        .filteredOn(field -> !SHARE_FIELD.equals(field.getName()))
        .filteredOn(field -> !NOTIFICATIONS_FIELD.equals(field.getName()))
        .filteredOn(field -> !MANAGER_LIST_FIELDS.contains(field.getName()))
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
        .contains("edge");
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
  @DisplayName(
      "Should leave Continue Watching membership to placements when a movie or episode is"
          + " described")
  void shouldLeaveContinueWatchingMembershipToPlacementsWhenAMovieOrEpisodeIsDescribed() {
    for (var type : List.of("Movie", "Episode")) {
      assertThat(objectType(type).getFieldDefinitions())
          .extracting(FieldDefinition::getName)
          .filteredOn(name -> name.startsWith("continueWatching"))
          .isEmpty();
    }
  }

  @ParameterizedTest(name = "Should let {0} be only {1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          ActiveStreamChange        | ActiveStream, EndedActiveStream
          ChangedProfileShare       | ProfileShare, RemovedProfileShare
          ContinueWatchingPlacement | ContinueWatchingEdge, RemovedFromList
          LibraryItemPlacement      | MediaEdge, RemovedFromList
          ManagerInvitationPlacement | ManagerInvitationEdge, RemovedFromList
          NotificationPlacement     | NotificationEdge, RemovedFromList
          ProfileManagerPlacement   | ProfileManagerEdge, RemovedFromList
          ProfileSharePlacement     | ProfileShareEdge, RemovedFromList
          RecentlyAddedPlacement    | RecentlyAddedEdge, RemovedFromList
          """)
  @DisplayName("Should give a removal its own type when a change can remove an item")
  void shouldGiveARemovalItsOwnTypeWhenAChangeCanRemoveAnItem(String union, String members) {
    assertThat(unionType(union).getMemberTypes())
        .extracting(AstPrinter::printAst)
        .containsExactly(members.split(", "));
  }

  @ParameterizedTest(name = "Should name what is gone by {1} in {0}")
  @CsvSource({
    "EndedActiveStream, playbackSessionId",
    "RemovedFromList, nodeId",
    "RemovedProfileShare, shareId"
  })
  @DisplayName("Should name what is gone by its id alone when a change removes an item")
  void shouldNameWhatIsGoneByItsIdAloneWhenAChangeRemovesAnItem(String type, String id) {
    assertThat(objectType(type).getFieldDefinitions())
        .extracting(field -> field.getName() + ": " + AstPrinter.printAst(field.getType()))
        .containsExactly(id + ": ID!");
  }

  @Test
  @DisplayName("Should implement OrderedEdge when a subscription change carries a list's edge")
  void shouldImplementOrderedEdgeWhenASubscriptionChangeCarriesAListsEdge() {
    var edgeTypes =
        subscriptionFields().stream()
            .flatMap(field -> changeFields(typeName(field.getType())))
            .flatMap(field -> typesOf(typeName(field.getType())))
            .filter(name -> name.endsWith("Edge"))
            .distinct()
            .toList();

    assertThat(edgeTypes)
        .contains(
            "MediaEdge",
            "ContinueWatchingEdge",
            "ProfileShareEdge",
            "NotificationEdge",
            "ProfileManagerEdge",
            "ManagerInvitationEdge")
        .allSatisfy(name ->
            assertThat(objectType(name).getImplements())
                .extracting(SubscriptionContractTest::typeName)
                .contains("OrderedEdge"));
  }

  // The fields of a change, and of the changes it lists, such as a watch-state change's Continue
  // Watching changes.
  private static Stream<FieldDefinition> changeFields(String typeName) {
    return SCHEMA.getType(typeName, ObjectTypeDefinition.class).stream()
        .flatMap(type -> type.getFieldDefinitions().stream())
        .flatMap(field ->
            typeName(field.getType()).endsWith("Change")
                ? Stream.concat(Stream.of(field), changeFields(typeName(field.getType())))
                : Stream.of(field));
  }

  // A placement is a union of the list's edge and RemovedFromList.
  private static Stream<String> typesOf(String typeName) {
    return SCHEMA
        .getType(typeName, UnionTypeDefinition.class)
        .map(union -> union.getMemberTypes().stream().map(SubscriptionContractTest::typeName))
        .orElseGet(() -> Stream.of(typeName));
  }

  private static String typeName(Type<?> type) {
    return switch (type) {
      case NonNullType nonNull -> typeName(nonNull.getType());
      case ListType list -> typeName(list.getType());
      case TypeName name -> name.getName();
      default -> throw new IllegalArgumentException("unexpected type " + type);
    };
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
}
