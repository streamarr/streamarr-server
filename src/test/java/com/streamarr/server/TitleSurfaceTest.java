package com.streamarr.server;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.controllers.authors.PolicySkippingAuthorEndpoint;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicyFollowingQuery;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicySkippingEndpoint;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicySkippingMutation;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicySkippingQuery;
import com.streamarr.server.graphql.architecturefixture.TitleSurfaceFixtures.PolicySkippingTitleField;
import com.streamarr.server.graphql.architecturefixture.controllers.auth.PolicySkippingOtherAuthEndpoint;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import graphql.language.FieldDefinition;
import graphql.language.ObjectTypeDefinition;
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
 * Guards the Content Ceiling (ADR 0015). Each data fetcher and media endpoint has to reach the
 * Profile's policy or stand in a list below with the reason. One branch, one implementation or one
 * loader that asks is enough, and a record's field of plain ids or text goes unnoticed.
 */
@Tag("UnitTest")
@DisplayName("Title Surface Tests")
class TitleSurfaceTest {

  /** People, devices, settings and library records. A rating added this way has no movie. */
  private static final Set<String> TELLS_NOTHING_ABOUT_TITLES =
      Set.of(
          "AmbientColors.theme",
          "HouseholdAdministration.accounts",
          "Me.languagePreferences",
          "Me.selectableProfiles",
          "Me.selectedProfile",
          "Me.usableHouseholds",
          "Mutation.acceptManagerInvitation",
          "Mutation.acceptProfileShare",
          "Mutation.addLibrary",
          "Mutation.addRating",
          "Mutation.administrativelyDeleteAccount",
          "Mutation.administrativelyDeleteProfile",
          "Mutation.administrativelyEndProfileShare",
          "Mutation.administrativelyGrantProfileManager",
          "Mutation.administrativelyRemoveProfileManager",
          "Mutation.administrativelyResetProfilePin",
          "Mutation.blockEsn",
          "Mutation.blockEsnServerWide",
          "Mutation.cancelAccountInvitation",
          "Mutation.cancelManagerInvitation",
          "Mutation.cancelProfileShare",
          "Mutation.changeEncoderPreset",
          "Mutation.changeIdleSegmentRetention",
          "Mutation.changeProfileKind",
          "Mutation.createHousehold",
          "Mutation.createProfile",
          "Mutation.declineManagerInvitation",
          "Mutation.deleteEmptyHousehold",
          "Mutation.deleteLastAccountAndHousehold",
          "Mutation.deleteLastAccountAndHouseholdPreservingPersonalProfile",
          "Mutation.deleteMyAccount",
          "Mutation.deleteProfile",
          "Mutation.disableAccount",
          "Mutation.enableAccount",
          "Mutation.endProfileShare",
          "Mutation.grantHouseholdAdmin",
          "Mutation.grantServerAdmin",
          "Mutation.inviteProfileManager",
          "Mutation.issueAccountInvitationForExistingProfile",
          "Mutation.issueAccountInvitationWithNewProfile",
          "Mutation.issuePasswordReset",
          "Mutation.offerProfileShare",
          "Mutation.rejectProfileShare",
          "Mutation.relinquishProfileManagement",
          "Mutation.removeLibrary",
          "Mutation.removeProfileManager",
          "Mutation.removeProfileMaximumAllowedRatingAge",
          "Mutation.removeProfilePin",
          "Mutation.renameAccount",
          "Mutation.renameHousehold",
          "Mutation.renameProfile",
          "Mutation.revokeDeviceRegistration",
          "Mutation.revokeHouseholdAdmin",
          "Mutation.revokeServerAdmin",
          "Mutation.setLanguagePreferences",
          "Mutation.setProfileMaximumAllowedRatingAge",
          "Mutation.setProfilePicture",
          "Mutation.setProfilePin",
          "Mutation.startLibraryRefresh",
          "Mutation.startLibraryScan",
          "Mutation.stopLibraryRefresh",
          "Mutation.stopLibraryScan",
          "Mutation.transferAccount",
          "Mutation.transferLastAccountAndDeleteHousehold",
          "Mutation.transferProfile",
          "Mutation.unblockEsn",
          "Mutation.unblockEsnServerWide",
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

  /**
   * Whoever holds a title has passed the policy already. A series, its seasons and its episodes
   * share one certification, and people and companies are never hidden.
   */
  private static final Set<String> BELONGS_TO_A_VISIBLE_TITLE =
      Set.of(
          "Company.images",
          "ContinueWatchingEdge.orderKey",
          "Episode.files",
          "Episode.images",
          "Episode.season",
          "Episode.selectedProfileState",
          "MediaEdge.orderKey",
          "MediaFile.chapterStatus",
          "MediaFile.chapters",
          "Movie.cast",
          "Movie.directors",
          "Movie.files",
          "Movie.genres",
          "Movie.images",
          "Movie.library",
          "Movie.ratings",
          "Movie.reviews",
          "Movie.selectedProfileState",
          "Movie.studios",
          "Movie.unmatched",
          "Person.images",
          "RecentlyAddedEdge.orderKey",
          "Season.episodes",
          "Season.images",
          "Season.selectedProfileState",
          "Season.series",
          "SelectedProfileState.languagePreference",
          "SelectedProfileState.profile",
          "SelectedProfileState.watchState",
          "Series.cast",
          "Series.directors",
          "Series.files",
          "Series.genres",
          "Series.images",
          "Series.library",
          "Series.seasons",
          "Series.selectedProfileState",
          "Series.studios",
          "Series.unmatched",
          "WatchState.lastWatchedAt",
          "WatchState.watchProgress",
          "WatchState.watchStatus",
          "WatchStateChange.items");

  /** Lists or counts files for a ServerAdmin, whatever Profile is selected. */
  private static final Set<String> ADMINISTERS_FILES =
      Set.of(
          "Library.administration",
          "LibraryAdministration.currentOperation",
          "LibraryAdministration.skippedFiles",
          "LibraryAdministration.unlistedEpisodeFiles",
          "LibraryOperation.progress");

  /**
   * Belongs to a stream that the policy let start. It plays to its end (ADR 0015), and its player
   * may read it, end it and report its position, also a little later. A ServerAdmin may end it.
   */
  private static final Set<String> SERVES_RUNNING_PLAYBACK =
      Set.of(
          "DirectPlayStreamSession.replacementSubtitleTracks",
          "HlsStreamSession.replacementSubtitleTracks",
          "Mutation.administrativelyEndPlaybackSession",
          "Mutation.destroyPlaybackSession",
          "Mutation.reportStreamSessionTimeline",
          "Query.playbackSession",
          "Subscription.playbackSessionChanged",
          "Subscription.playbackSubtitleExtractionFinished");

  /**
   * Fields without a data fetcher of their own. The method that made the record asked for the
   * policy, or had a visible title or a running stream. These fields of a Library tell nothing of a
   * title.
   */
  private static final Set<String> ANSWERED_BY_THE_RECORD =
      Set.of(
          "ActiveStream.media",
          "ClearLanguageOverridePayload.item",
          "ContinueWatchingConnection.edges",
          "ContinueWatchingEdge.node",
          "CreatePlaybackSessionPayload.playbackSession",
          "Image.variants",
          "Library.backend",
          "Library.id",
          "Library.name",
          "Library.type",
          "MarkUnwatchedPayload.item",
          "MarkWatchedPayload.item",
          "MediaConnection.edges",
          "MediaEdge.node",
          "Movie.contentRating",
          "PlaybackSession.currentFormatAttempt",
          "ProfileActivityConnection.edges",
          "ProfileActivityEdge.node",
          "ReadyPlaybackFormatAttempt.streamSession",
          "RecentlyAddedConnection.edges",
          "RecentlyAddedEdge.node",
          "RecentlyAddedMedia.item",
          "RecentlyAddedMediaChange.placement",
          "ReportPlaybackFormatFailurePayload.playbackSession",
          "Series.contentRating",
          "SetLanguageOverridePayload.item",
          "SwitchPlaybackAudioTrackPayload.playbackSession",
          "SwitchPlaybackSubtitleTrackPayload.playbackSession");

  /** Parts of a title and facts about one. Each type of a visible title above counts as well. */
  private static final Set<String> TELLS_ABOUT_A_TITLE =
      Set.of(
          "AlphabetIndex",
          "Chapter",
          "ContentRating",
          "DirectPlayStreamSession",
          "HlsStreamSession",
          "Image",
          "ImageVariant",
          "LibraryItemChange",
          "PlaybackSession",
          "ProfileActivityDetails",
          "Rating",
          "RemovedFromList",
          "RemovedLibraryItem",
          "Review",
          "StreamSession",
          "WatchProgress");

  private static final Set<String> NEVER_HIDDEN = Set.of("Company", "Person");

  private static final TypeDefinitionRegistry SCHEMA = loadSchema();

  @Test
  @DisplayName("Should reach the Profile's policy when a surface can tell about a title")
  void shouldReachProfilePolicyWhenSurfaceCanTellAboutTitle() {
    var production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.streamarr.server");
    var explained =
        Stream.of(
                TELLS_NOTHING_ABOUT_TITLES,
                BELONGS_TO_A_VISIBLE_TITLE,
                ADMINISTERS_FILES,
                SERVES_RUNNING_PLAYBACK)
            .flatMap(Collection::stream)
            .toList();

    assertThat(surfacesWithoutPolicy(production)).containsExactlyInAnyOrderElementsOf(explained);
    assertThat(fieldsAnsweredByRecords(SCHEMA, fetchedFields(production)))
        .containsExactlyInAnyOrderElementsOf(ANSWERED_BY_THE_RECORD);
  }

  @Test
  @DisplayName("Should report every kind of data fetcher and an endpoint when they skip the policy")
  void shouldReportEveryKindOfDataFetcherAndEndpointWhenTheySkipPolicy() {
    var fixtures =
        new ClassFileImporter()
            .importClasses(
                PolicyFollowingQuery.class,
                PolicySkippingQuery.class,
                PolicySkippingTitleField.class,
                PolicySkippingMutation.class,
                PolicySkippingEndpoint.class,
                PolicySkippingAuthorEndpoint.class,
                PolicySkippingOtherAuthEndpoint.class,
                TitleVisibilityService.class);

    assertThat(surfacesWithoutPolicy(fixtures))
        .containsExactlyInAnyOrder(
            "Query.movie",
            "Movie.similarMovies",
            "Mutation.addToWatchlist",
            "PolicySkippingEndpoint.poster",
            "PolicySkippingAuthorEndpoint.poster",
            "PolicySkippingOtherAuthEndpoint.poster");
  }

  @Test
  @DisplayName("Should report a field when a record answers it with a title or for a Library")
  void shouldReportFieldWhenRecordAnswersItWithTitleOrForLibrary() {
    var schema =
        new SchemaParser()
            .parse(
                """
                union Media = Movie | Person
                type Movie { name: String }
                type Person { name: String, movieRatings: [Rating!]!, watched: WatchState }
                extend type Person { movies: [Movie!]! }
                type Library { titleCount: Int, items: [Media!]! }
                type Shelf { media: Media, name: String }
                type Genre { shelf: Shelf, parent: Genre, theme: Theme, mood: Mood, color: Color }
                type Color { hex: String }
                union Theme = Color
                extend union Theme = Chapter
                type Chapter { title: String }
                interface Mood { name: String }
                type Season implements Mood { name: String }
                type Me { recentActivity: ProfileActivityDetails, art: ImageVariant, letters: AlphabetIndex }
                extend type Me { lastChange: WatchStateChange, added: LibraryItemChange, playing: PlaybackSession, rated: ContentRating }
                extend type Me { hls: HlsStreamSession, directPlay: DirectPlayStreamSession }
                """);

    assertThat(fieldsAnsweredByRecords(schema, Set.of("Library.items")))
        .containsExactlyInAnyOrder(
            "Genre.shelf",
            "Genre.parent",
            "Genre.theme",
            "Genre.mood",
            "Me.recentActivity",
            "Me.art",
            "Me.letters",
            "Me.lastChange",
            "Me.added",
            "Me.playing",
            "Me.rated",
            "Me.hls",
            "Me.directPlay",
            "Person.movies",
            "Person.movieRatings",
            "Person.watched",
            "Library.titleCount",
            "Shelf.media");
  }

  private static Set<String> surfacesWithoutPolicy(JavaClasses classes) {
    var surfaces = new TreeSet<String>();
    for (var method : methodsOf(classes)) {
      if (reachesPolicy(method)) {
        continue;
      }

      fetchedFields(method).forEach(surfaces::add);
      if (isMediaEndpoint(method)) {
        surfaces.add(method.getOwner().getSimpleName() + "." + method.getName());
      }
    }

    return surfaces;
  }

  private static List<JavaMethod> methodsOf(JavaClasses classes) {
    return classes.stream().flatMap(type -> type.getMethods().stream()).toList();
  }

  private static Set<String> fetchedFields(JavaClasses classes) {
    return methodsOf(classes).stream()
        .flatMap(TitleSurfaceTest::fetchedFields)
        .collect(Collectors.toSet());
  }

  private static Stream<String> fetchedFields(JavaMethod method) {
    if (!method.isMetaAnnotatedWith(DgsData.class) && !method.isAnnotatedWith(DgsData.List.class)) {
      return Stream.empty();
    }

    return AnnotatedElementUtils.getMergedRepeatableAnnotations(method.reflect(), DgsData.class)
        .stream()
        .map(data -> data.parentType() + "." + nameOf(data, method));
  }

  private static String nameOf(DgsData data, JavaMethod method) {
    return data.field().isEmpty() ? method.getName() : data.field();
  }

  private static boolean isMediaEndpoint(JavaMethod method) {
    return method.isMetaAnnotatedWith(RequestMapping.class)
        && !resideInAPackage("com.streamarr.server.controllers.auth..").test(method.getOwner());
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
            .flatMap(TitleSurfaceTest::withImplementations)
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

  /** A call of an interface method may run each implementation in the server. */
  private static Stream<JavaCodeUnit> withImplementations(JavaCodeUnit unit) {
    if (!unit.getModifiers().contains(JavaModifier.ABSTRACT)) {
      return Stream.of(unit);
    }

    var parameters =
        unit.getRawParameterTypes().stream().map(JavaClass::getName).toArray(String[]::new);
    return unit.getOwner().getAllSubclasses().stream()
        .flatMap(type -> type.tryGetMethod(unit.getName(), parameters).stream());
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

  /**
   * Fields without a data fetcher that hold a title, or an object whose own such fields lead to
   * one. A Library's count or letter tells of a title too.
   */
  private static Set<String> fieldsAnsweredByRecords(
      TypeDefinitionRegistry schema, Set<String> fetchedFields) {
    return objectTypesOf(schema)
        .flatMap(type ->
            fieldsOfRecord(schema, type.getName(), fetchedFields)
                .filter(field ->
                    type.getName().equals("Library") || leadsToTitle(schema, field, fetchedFields))
                .map(field -> type.getName() + "." + field.getName()))
        .collect(Collectors.toSet());
  }

  private static boolean leadsToTitle(
      TypeDefinitionRegistry schema, FieldDefinition start, Set<String> fetchedFields) {
    var seen = new HashSet<String>(Set.of(typeOf(start)));
    var open = new ArrayDeque<String>(seen);
    while (!open.isEmpty()) {
      var type = open.remove();
      if (tellsAboutTitle(type)) {
        return true;
      }

      Stream.concat(
              membersOf(schema, type),
              fieldsOfRecord(schema, type, fetchedFields).map(TitleSurfaceTest::typeOf))
          .filter(seen::add)
          .forEach(open::add);
    }

    return false;
  }

  // A field of such a type has no policy check of its own when it trusts whoever made the record.
  private static boolean tellsAboutTitle(String type) {
    return TELLS_ABOUT_A_TITLE.contains(type)
        || !NEVER_HIDDEN.contains(type)
            && BELONGS_TO_A_VISIBLE_TITLE.stream().anyMatch(field -> field.startsWith(type + "."));
  }

  private static String typeOf(FieldDefinition field) {
    return TypeInfo.typeInfo(field.getType()).getName();
  }

  private static Stream<ObjectTypeDefinition> objectTypesOf(TypeDefinitionRegistry schema) {
    return Stream.concat(
        schema.getTypes(ObjectTypeDefinition.class).stream(),
        schema.objectTypeExtensions().values().stream().flatMap(List::stream));
  }

  private static Stream<FieldDefinition> fieldsOfRecord(
      TypeDefinitionRegistry schema, String type, Set<String> fetchedFields) {
    return objectTypesOf(schema)
        .filter(definition -> definition.getName().equals(type))
        .flatMap(definition -> definition.getFieldDefinitions().stream())
        .filter(field -> !fetchedFields.contains(type + "." + field.getName()));
  }

  /** The object types that a union or an interface stands for. */
  private static Stream<String> membersOf(TypeDefinitionRegistry schema, String type) {
    var unions =
        Stream.concat(
            schema.getTypes(UnionTypeDefinition.class).stream(),
            schema.unionTypeExtensions().values().stream().flatMap(List::stream));
    return Stream.concat(
        unions
            .filter(union -> union.getName().equals(type))
            .flatMap(union -> union.getMemberTypes().stream())
            .map(member -> ((TypeName) member).getName()),
        objectTypesOf(schema)
            .filter(object ->
                object.getImplements().stream()
                    .anyMatch(parent -> ((TypeName) parent).getName().equals(type)))
            .map(ObjectTypeDefinition::getName));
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
