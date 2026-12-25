package com.streamarr.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicyFollowingQuery;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicySkippingEndpoint;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicySkippingQuery;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import graphql.language.ImplementingTypeDefinition;
import graphql.language.InterfaceTypeDefinition;
import graphql.language.ObjectTypeDefinition;
import graphql.language.TypeDefinition;
import graphql.language.TypeName;
import graphql.language.UnionTypeDefinition;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import graphql.schema.idl.TypeInfo;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.dataloader.MappedBatchLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Guards the Content Ceiling (ADR 0015). Every data fetcher and endpoint that can tell about a
 * title has to reach the Profile's policy through its calls, or stand in one of the lists below.
 */
@Tag("UnitTest")
@DisplayName("Title Surface Tests")
class TitleSurfaceTest {

  /** Types that belong to one title. Whoever holds one has passed the policy already. */
  private static final Set<String> TITLE_TYPES =
      Set.of(
          "Movie",
          "Series",
          "Season",
          "Episode",
          "MediaFile",
          "Rating",
          "Review",
          "SelectedProfileState",
          "PlaybackSession",
          "HlsStreamSession",
          "DirectPlayStreamSession");

  /** Types whose every field is a surface, because a count or a letter also tells about titles. */
  private static final Set<String> LISTING_TYPES = Set.of("Query", "Subscription", "Library");

  /** People, devices, settings and library records. A rating added this way has no movie. */
  private static final Set<String> TELLS_NOTHING_ABOUT_TITLES =
      Set.of(
          "Mutation.addRating",
          "Query.accountAdministration",
          "Query.accountInvitationProfilePreview",
          "Query.accountInvitations",
          "Query.encoderPresetSetting",
          "Query.esnBlocks",
          "Query.householdAdministration",
          "Query.householdDeletionPreview",
          "Query.householdDevices",
          "Query.households",
          "Query.idleSegmentRetentionSetting",
          "Query.libraries",
          "Query.library",
          "Query.me",
          "Query.pendingManagerInvitations",
          "Query.pendingManagerInvitationsForProfile",
          "Query.pendingShareOffers",
          "Query.profileAdministration",
          "Query.profileSharePreview",
          "Query.profileShares",
          "Query.securityAuditEvents",
          "Query.serverEsnBlocks",
          "Subscription.libraryAdded",
          "Subscription.libraryRemoved",
          "Subscription.libraryStatusChanged");

  /** Lists files to a ServerAdmin, whose authority does not depend on the selected Profile. */
  private static final Set<String> ADMINISTERS_FILES = Set.of("Library.administration");

  /** A stream that is already running plays to its end (ADR 0015). */
  private static final Set<String> SERVES_RUNNING_STREAM =
      Set.of(
          "StreamController.getAudioRenditionInitSegment",
          "StreamController.getAudioRenditionPlaylist",
          "StreamController.getAudioRenditionSegment",
          "StreamController.getFont",
          "StreamController.getInitSegment",
          "StreamController.getMediaPlaylist",
          "StreamController.getMultivariantPlaylist",
          "StreamController.getOriginalDocument",
          "StreamController.getSegment",
          "StreamController.getSource",
          "StreamController.getSourceHeaders",
          "StreamController.getSubtitlePlaylist",
          "StreamController.getSubtitleSegment",
          "StreamController.getVariantInitSegment",
          "StreamController.getVariantMediaPlaylist",
          "StreamController.getVariantSegment");

  /**
   * A restricted Profile still sees every title here. Issue 1017 is done when this list is gone.
   */
  private static final Set<String> STILL_OPEN =
      Set.of(
          "LibraryItemChange.item",
          "Mutation.createPlaybackSession",
          "Mutation.reportPlaybackFormatFailure",
          "Mutation.switchPlaybackAudioTrack",
          "Mutation.switchPlaybackSubtitleTrack",
          "Query.activeStreams",
          "Query.continueWatching",
          "Query.playbackSession",
          "Query.profileActivity",
          "Subscription.activeStreamsChanged",
          "Subscription.libraryItemAdded",
          "Subscription.libraryItemCountChanged",
          "Subscription.libraryItemRemoved",
          "Subscription.libraryItemUpdated",
          "Subscription.playbackSessionChanged",
          "Subscription.playbackSubtitleExtractionFinished",
          "Subscription.watchStateChanged",
          "WatchStateChange.continueWatching",
          "WatchStateChange.items");

  private static final TypeDefinitionRegistry SCHEMA = loadSchema();

  @Test
  @DisplayName("Should reach the Profile's policy when a surface can tell about a title")
  void shouldReachProfilePolicyWhenSurfaceCanTellAboutTitle() {
    var production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.streamarr.server");
    var explained =
        Stream.of(TELLS_NOTHING_ABOUT_TITLES, ADMINISTERS_FILES, SERVES_RUNNING_STREAM, STILL_OPEN)
            .flatMap(Collection::stream)
            .toList();

    assertThat(surfacesWithoutPolicy(production)).containsExactlyInAnyOrderElementsOf(explained);
  }

  @Test
  @DisplayName("Should report a query and an endpoint when they skip the policy")
  void shouldReportQueryAndEndpointWhenTheySkipPolicy() {
    var fixtures =
        new ClassFileImporter()
            .importClasses(
                PolicyFollowingQuery.class,
                PolicySkippingQuery.class,
                PolicySkippingEndpoint.class,
                TitleVisibilityService.class);

    assertThat(surfacesWithoutPolicy(fixtures))
        .containsExactlyInAnyOrder("Query.movie", "PolicySkippingEndpoint.poster");
  }

  private static Set<String> surfacesWithoutPolicy(JavaClasses classes) {
    var methods = classes.stream().flatMap(type -> type.getMethods().stream()).toList();
    var fetchedFields =
        methods.stream().flatMap(TitleSurfaceTest::fetchedFields).collect(Collectors.toSet());

    var surfaces = new TreeSet<String>();
    for (var method : methods) {
      if (reachesPolicy(method)) {
        continue;
      }

      fetchedFields(method)
          .filter(field -> field.canTellAboutTitle(fetchedFields))
          .map(Field::toString)
          .forEach(surfaces::add);
      if (isMediaEndpoint(method)) {
        surfaces.add(method.getOwner().getSimpleName() + "." + method.getName());
      }
    }

    return surfaces;
  }

  private static Stream<Field> fetchedFields(JavaMethod method) {
    if (!method.isMetaAnnotatedWith(DgsData.class) && !method.isAnnotatedWith(DgsData.List.class)) {
      return Stream.empty();
    }

    return AnnotatedElementUtils.getMergedRepeatableAnnotations(method.reflect(), DgsData.class)
        .stream()
        .map(data -> new Field(data.parentType(), nameOf(data, method)));
  }

  private static String nameOf(DgsData data, JavaMethod method) {
    return data.field().isEmpty() ? method.getName() : data.field();
  }

  private static boolean isMediaEndpoint(JavaMethod method) {
    return method.isMetaAnnotatedWith(RequestMapping.class)
        && !method.getOwner().getPackageName().contains(".controllers.auth");
  }

  /** Follows the calls of a method, also from its lambdas, through the server's own classes. */
  private static boolean reachesPolicy(JavaMethod start) {
    var seen = new HashSet<JavaCodeUnit>(List.of(start));
    var open = new ArrayDeque<JavaCodeUnit>(seen);
    while (!open.isEmpty()) {
      for (var target : targetsOf(open.remove())) {
        if (isPolicy(target)) {
          return true;
        }

        Stream.concat(target.resolveMember().stream(), loadersOf(target))
            .filter(seen::add)
            .forEach(open::add);
      }
    }

    return false;
  }

  private static List<CodeUnitAccessTarget> targetsOf(JavaCodeUnit unit) {
    return Stream.<JavaCodeUnitAccess<?>>concat(
            unit.getCallsFromSelf().stream(), unit.getCodeUnitReferencesFromSelf().stream())
        .<CodeUnitAccessTarget>map(JavaCodeUnitAccess::getTarget)
        .toList();
  }

  /** A loader key hands the work to the data loader that takes such keys. */
  private static Stream<JavaMethod> loadersOf(CodeUnitAccessTarget target) {
    if (!target.getOwner().getSimpleName().endsWith("LoaderKey")) {
      return Stream.empty();
    }

    return target.getOwner().getDirectDependenciesToSelf().stream()
        .map(Dependency::getOriginClass)
        .filter(type -> type.isAssignableTo(MappedBatchLoader.class))
        .flatMap(loader -> loader.getMethods().stream());
  }

  private static boolean isPolicy(CodeUnitAccessTarget target) {
    return target.getOwner().isEquivalentTo(AuthorizationService.class)
        && target.getName().equals("contentVisibility");
  }

  private record Field(String parent, String name) {

    private boolean canTellAboutTitle(Set<Field> fetchedFields) {
      if (TITLE_TYPES.contains(parent)) {
        return false;
      }

      return LISTING_TYPES.contains(parent) || leadsToTitle(fetchedFields);
    }

    /** Whether the answer holds a title without the help of another data fetcher. */
    private boolean leadsToTitle(Set<Field> fetchedFields) {
      var seen = new HashSet<String>();
      var open = new ArrayDeque<String>(List.of(typeOf(parent, name)));
      while (!open.isEmpty()) {
        var type = open.remove();
        if (TITLE_TYPES.contains(type)) {
          return true;
        }

        if (seen.add(type)) {
          open.addAll(typesBelow(type, fetchedFields));
        }
      }

      return false;
    }

    @Override
    public String toString() {
      return parent + "." + name;
    }
  }

  private static List<String> typesBelow(String typeName, Set<Field> fetchedFields) {
    return switch (definitionOf(typeName)) {
      case UnionTypeDefinition union ->
          union.getMemberTypes().stream().map(member -> ((TypeName) member).getName()).toList();
      case InterfaceTypeDefinition parent ->
          SCHEMA.getAllImplementationsOf(parent).stream()
              .map(ImplementingTypeDefinition::getName)
              .toList();
      case ObjectTypeDefinition object ->
          object.getFieldDefinitions().stream()
              .filter(field -> !fetchedFields.contains(new Field(typeName, field.getName())))
              .map(field -> TypeInfo.typeInfo(field.getType()).getName())
              .toList();
      case null, default -> List.of();
    };
  }

  private static String typeOf(String parent, String name) {
    var extensions = SCHEMA.objectTypeExtensions().getOrDefault(parent, List.of());
    return Stream.concat(Stream.of(definitionOf(parent)), extensions.stream())
        .flatMap(type -> ((ImplementingTypeDefinition<?>) type).getFieldDefinitions().stream())
        .filter(field -> field.getName().equals(name))
        .map(field -> TypeInfo.typeInfo(field.getType()).getName())
        .findFirst()
        .orElseThrow();
  }

  private static TypeDefinition<?> definitionOf(String typeName) {
    return SCHEMA.getTypeOrNull(typeName);
  }

  private static TypeDefinitionRegistry loadSchema() {
    var registry = new TypeDefinitionRegistry();
    try (var files = Files.list(Path.of("src/main/resources/schema"))) {
      for (var file : files.toList()) {
        registry.merge(new SchemaParser().parse(Files.readString(file)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    return registry;
  }
}
