package com.streamarr.server;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaCall.Predicates.target;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.RECORDS;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.annotatedWith;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.name;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.nameMatching;
import static com.tngtech.archunit.core.domain.properties.HasOwner.Predicates.With.owner;
import static com.tngtech.archunit.core.domain.properties.HasParameterTypes.Predicates.rawParameterTypes;
import static com.tngtech.archunit.lang.conditions.ArchConditions.have;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.google.protobuf.ByteString;
import com.streamarr.architecturefixture.ZonedDateTimeAttributeFixtures.ZonedDateTimeEmbeddable;
import com.streamarr.architecturefixture.ZonedDateTimeAttributeFixtures.ZonedDateTimeEntity;
import com.streamarr.architecturefixture.ZonedDateTimeAttributeFixtures.ZonedDateTimeMappedSuperclass;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.BenignRuntimeInspection;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.EngineDependency;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.ProbeDependency;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.ProcessBuilderLaunch;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.ProcessBuilderReference;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeArrayCommand;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeArrayDirectory;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeArrayEnvironment;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeMethodReference;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeStringCommand;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeStringDirectory;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.RuntimeStringEnvironment;
import com.streamarr.server.architecturefixture.WorkerBoundaryFixtures.WorkerDependency;
import com.streamarr.server.config.security.PasswordEncoderConfig;
import com.streamarr.server.controllers.architecturefixture.DirectControllerAccountPasswordMatchFixture;
import com.streamarr.server.domain.architecturefixture.ExceptionsPackageDomainFixture;
import com.streamarr.server.domain.architecturefixture.RuntimeFrameworkDomainFixtures.GrpcDependency;
import com.streamarr.server.domain.architecturefixture.RuntimeFrameworkDomainFixtures.ProtobufDependency;
import com.streamarr.server.domain.architecturefixture.RuntimeFrameworkDomainFixtures.SchedulingDependency;
import com.streamarr.server.domain.architecturefixture.RuntimeFrameworkDomainFixtures.SpringDependency;
import com.streamarr.server.domain.media.ImageSize;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.graphql.architecturefixture.PasswordEncodingResolverFixture;
import com.streamarr.server.jooq.generated.enums.NotificationForm;
import com.streamarr.server.jooq.generated.enums.RequestResolution;
import com.streamarr.server.jooq.generated.tables.Notification;
import com.streamarr.server.jooq.generated.tables.records.NotificationRecord;
import com.streamarr.server.properties.architecturefixture.DomainDependentPropertiesFixture;
import com.streamarr.server.repositories.JooqQueryHelper;
import com.streamarr.server.repositories.Keyset;
import com.streamarr.server.repositories.architecturefixture.RepositoryQueryFixture;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.notification.architecturefixture.ForeignShareReadFixture;
import com.streamarr.server.services.CompanyService;
import com.streamarr.server.services.CreditService;
import com.streamarr.server.services.GenreService;
import com.streamarr.server.services.PersonService;
import com.streamarr.server.services.RootServiceCycleFixture;
import com.streamarr.server.services.architecturefixture.DirectAccountPasswordMatchFixture;
import com.streamarr.server.services.architecturefixture.DirectGenreServiceFixture;
import com.streamarr.server.services.architecturefixture.DirectManagerGrantWriteFixture;
import com.streamarr.server.services.architecturefixture.DirectManagerInvitationWriteFixture;
import com.streamarr.server.services.architecturefixture.DirectShareWriteFixture;
import com.streamarr.server.services.architecturefixture.IncomingHttpServiceFixture;
import com.streamarr.server.services.architecturefixture.IncomingWebRequestServiceFixture;
import com.streamarr.server.services.architecturefixture.ReactiveServiceFixture;
import com.streamarr.server.services.architecturefixture.SubdomainServiceCycleFixture;
import com.streamarr.server.services.auth.AccountPasswordVerifier;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.LoginService;
import com.streamarr.server.services.auth.PasswordTimingEqualizer;
import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileManagerLifecycle;
import com.streamarr.server.services.auth.ProfilePinVerifier;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.auth.architecturefixture.RequestServiceThreads;
import com.streamarr.server.services.authorization.AuthorizationDecider;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.DirectAuthorizationDeciderFixture;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import com.streamarr.server.services.events.notification.architecturefixture.ModuleBoundSnapshotFixture;
import com.streamarr.server.services.library.MovieFileProcessor;
import com.streamarr.server.services.library.SeriesFileProcessor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.CommonForkJoinPool;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.DefaultAsyncExecutor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.DefaultDelayedExecutor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryExecutorReference;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryFixedPool;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryForkJoinPool;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryParallelStream;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryParallelStreamSwitch;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryScheduledPoolConstructor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinarySpringTaskExecutor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryThreadBuilder;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryThreadConstructor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryThreadPoolConstructor;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryTimer;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.OrdinaryVirtualThreadStart;
import com.streamarr.server.services.library.architecturefixture.SystemWorkThreadFixtures.SystemWorkThreads;
import com.streamarr.server.services.notification.architecturefixture.ShareChangeListenerFixture;
import com.streamarr.server.services.streaming.RootStreamingCycleFixture;
import com.streamarr.server.services.streaming.RootStreamingValueFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;
import com.streamarr.server.services.streaming.remote.RemoteStreamingCycleFixture;
import com.streamarr.server.services.streaming.remote.architecturefixture.AllowedWorkerProtocolFixture;
import com.streamarr.transcode.engine.architecturefixture.EngineImplementationFixture;
import com.streamarr.transcode.probe.architecturefixture.ProbeImplementationFixture;
import com.streamarr.transcode.worker.architecturefixture.WorkerImplementationFixture;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;
import com.tngtech.archunit.library.dependencies.Slices;
import io.grpc.ManagedChannel;
import io.nats.client.Connection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.MappedSuperclass;
import java.nio.file.Path;
import java.nio.file.WatchService;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.Timer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ThreadFactory;
import java.util.function.Predicate;
import java.util.stream.BaseStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Query;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

@Tag("UnitTest")
@DisplayName("Architecture Rules")
@AnalyzeClasses(
    packages = "com.streamarr.server",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

  private static final String SERVICES_PACKAGE = "com.streamarr.server.services";
  private static final String STREAMING_PACKAGE = SERVICES_PACKAGE + ".streaming";
  private static final ServiceDomainSliceAssignment STREAMING_SLICES =
      new ServiceDomainSliceAssignment(STREAMING_PACKAGE);
  private static final ArchRule streamingPackagesMustBeFreeOfCycles =
      slices().assignedFrom(STREAMING_SLICES).should().beFreeOfCycles();
  private static final String[] NOTIFICATIONS_MODULE = {
    "com.streamarr.server.services.notification..",
    "com.streamarr.server.repositories.notification.."
  };

  @Test
  @DisplayName("Should exclude worker implementations when importing production code")
  void shouldExcludeWorkerImplementationsWhenImportingProductionCode() {
    var productionClasses =
        new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages("com.streamarr");

    noClasses()
        .that()
        .resideOutsideOfPackage("com.streamarr.transcode.v1..")
        .should()
        .resideInAPackage("com.streamarr.transcode..")
        .as("The server owns the wire contract and contains no worker implementation")
        .check(productionClasses);
  }

  @ArchTest
  static final ArchRule domainMustNotDependOnOuterLayers =
      noClasses()
          .that()
          .resideInAPackage("..domain..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "..services..",
              "..repositories..",
              "..graphql..",
              "com.streamarr.server.exceptions..")
          .as("Domain must not depend on services, repositories, graphql, or exceptions");

  private static final ArchRule domainMustNotDependOnRuntimeFrameworks =
      noClasses()
          .that()
          .resideInAPackage("..domain..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "io.grpc..",
              "com.google.protobuf..",
              "org.springframework..",
              "com.github.kagkarlsson..")
          .as("Domain must not depend on gRPC, Protobuf, Spring or db-scheduler");

  @ArchTest
  static final ArchRule tmdbTypesMustNotLeakOutsideMetadata =
      noClasses()
          .that()
          .resideOutsideOfPackage("..services.metadata..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("..services.metadata.tmdb..")
          .as("TMDB types must not be used outside metadata package");

  private static final ArchRule workerProtocolTypesMustNotLeakOutsideRemotePackage =
      noClasses()
          .that()
          .resideOutsideOfPackage("..services.streaming.remote..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "com.streamarr.transcode.v1..",
              "com.streamarr.server.services.streaming.remote.protocol..")
          .as("Worker wire-protocol types must not be used outside services.streaming.remote");

  private static final ArchRule serverClassesMustNotDependOnProcessBuilder =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server..")
          .should()
          .dependOnClassesThat(equivalentTo(ProcessBuilder.class))
          .as("Server classes must not depend on ProcessBuilder");

  private static final ArchRule serverClassesMustNotExecuteRuntimeProcesses =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server..")
          .should()
          .accessTargetWhere(
              JavaAccess.Predicates.target(owner(equivalentTo(Runtime.class)))
                  .and(JavaAccess.Predicates.target(name("exec"))))
          .as("Server classes must not execute processes through Runtime.exec");

  private static final ArchRule serverClassesMustNotDependOnWorkerImplementations =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "com.streamarr.transcode.engine..",
              "com.streamarr.transcode.probe..",
              "com.streamarr.transcode.worker..")
          .as("Server classes must not depend on worker execution implementations");

  @ArchTest
  static final ArchRule serverWorkerBoundary =
      CompositeArchRule.of(workerProtocolTypesMustNotLeakOutsideRemotePackage)
          .and(serverClassesMustNotDependOnProcessBuilder)
          .and(serverClassesMustNotExecuteRuntimeProcesses)
          .and(serverClassesMustNotDependOnWorkerImplementations);

  @ArchTest
  static final ArchRule controllersMustNotDependOnRepositories =
      noClasses()
          .that()
          .resideInAPackage("..controllers..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("..repositories..")
          .as("Controllers must not depend on repositories");

  @ArchTest
  static final ArchRule graphqlMustNotDependOnRepositories =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server.graphql..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("com.streamarr.server.repositories..")
          .as(
              "GraphQL classes must not depend on repositories; they read and write through"
                  + " services");

  @ArchTest
  static final ArchRule servicesMustNotDependOnGraphql =
      noClasses()
          .that()
          .resideInAPackage("..services..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("..graphql..")
          .as("Services must not depend on graphql");

  @ArchTest
  static final ArchRule servicesMustNotDependOnDrivingAdapterTypes =
      noClasses()
          .that()
          .resideInAPackage("..services..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "jakarta.servlet..",
              "com.netflix.graphql.dgs..",
              "graphql..",
              "org.springframework.http..",
              "org.springframework.web.context.request..")
          .as("Services receive protocol data explicitly and must not depend on HTTP or DGS types");

  @ArchTest
  static final ArchRule reactiveTypesMustStayInGraphqlLayer =
      noClasses()
          .that()
          .resideOutsideOfPackage("..graphql..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("reactor..", "org.reactivestreams..")
          .as(
              "Reactive types stay in the GraphQL layer; services, domain and repositories use"
                  + " virtual threads");

  @ArchTest
  static final ArchRule servicesMustNotDependOnJooq =
      noClasses()
          .that()
          .resideInAPackage("..services..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("org.jooq..")
          .as("Services must not depend on jOOQ; DSLContext stays in repositories");

  // A transactional controller or resolver would run several service calls in one persistence
  // context, where JPA can return a stale copy after a jOOQ write (docs/agents/persistence.md).
  private static final String TRANSACTION_BOUNDARY_REASON =
      "Controllers and resolvers must not be @Transactional — transaction boundaries belong in"
          + " services so each call gets its own persistence context";

  @ArchTest
  static final ArchRule controllersAndResolversMustNotBeTransactional =
      noClasses()
          .that()
          .resideInAnyPackage("..controllers..", "..graphql..")
          .should()
          .beAnnotatedWith(Transactional.class)
          .as(TRANSACTION_BOUNDARY_REASON);

  @ArchTest
  static final ArchRule controllerAndResolverMethodsMustNotBeTransactional =
      noMethods()
          .that()
          .areDeclaredInClassesThat()
          .resideInAnyPackage("..controllers..", "..graphql..")
          .should()
          .beAnnotatedWith(Transactional.class)
          .as(TRANSACTION_BOUNDARY_REASON);

  @ArchTest
  static final ArchRule controllersAndResolversMustNotAuthorizeUseCases =
      noClasses()
          .that()
          .resideInAnyPackage("..controllers..", "..graphql..")
          .should()
          .callMethodWhere(
              target(owner(assignableTo(AuthorizationService.class)))
                  .and(target(name("decide").or(name("requireAllowed")))))
          .as(
              "Resolvers and controllers adapt identity and protocol data; services authorize"
                  + " use cases");

  @ArchTest
  static final ArchRule servicesMustReceiveAuthenticatedIdentityFromAdapters =
      noClasses()
          .that()
          .resideInAPackage("..services..")
          .and()
          .resideOutsideOfPackage("..services.authorization..")
          .should()
          .callMethodWhere(
              target(owner(assignableTo(AuthorizationService.class)))
                  .and(target(name("currentIdentity"))))
          .as(
              "Application services receive authenticated identity explicitly from adapters;"
                  + " only the authorization facade resolves it from the security context");

  // The library services call the filepath, parsers, streaming, and task services; a dependency
  // back the other way puts them in a cycle. FilepathCodec did exactly that from the library
  // package until it moved to services.filepath.
  @ArchTest
  static final ArchRule servicesBelowLibraryMustNotDependOnLibrary =
      noClasses()
          .that()
          .resideInAnyPackage(
              "..services.filepath..",
              "..services.parsers..",
              "..services.streaming..",
              "..services.task..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("..services.library..")
          .as(
              "Filepath, parsers, streaming, and task services must remain below the library"
                  + " services that call them; shared helpers belong in a package both may depend"
                  + " on");

  // The catalog services in the root services package request artwork, so a dependency back from
  // artwork to them puts the two in a cycle.
  @ArchTest
  static final ArchRule artworkMustNotDependOnCatalogServices =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server.services.artwork..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage(SERVICES_PACKAGE)
          .as(
              "Artwork services must remain below the catalog services in the root services"
                  + " package that request artwork");

  @ArchTest
  static final ArchRule repositoriesMustNotDependOnServices =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server.repositories..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("com.streamarr.server.services..")
          .as(
              "Repositories must remain below services in the dependency direction; the types"
                  + " both use belong in domain");

  // Config wires the application and may depend on every layer, so a dependency back into config
  // from any other package puts the two in a cycle.
  @ArchTest
  static final ArchRule classesOutsideConfigMustNotDependOnConfig =
      noClasses()
          .that()
          .resideOutsideOfPackage("com.streamarr.server.config..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("com.streamarr.server.config..")
          .as(
              "Classes outside config must not depend on config, which wires the application from"
                  + " above every layer; configuration properties belong in properties");

  @ArchTest
  static final ArchRule configurationPropertiesMustResideInProperties =
      classes()
          .that()
          .areAnnotatedWith(ConfigurationProperties.class)
          .should()
          .resideInAPackage("com.streamarr.server.properties..")
          .as(
              "Types that bind configuration must reside in properties, the package that every"
                  + " layer may import");

  @ArchTest
  static final ArchRule propertiesMustNotDependOnOtherProjectPackages =
      noClasses()
          .that()
          .resideInAPackage("com.streamarr.server.properties..")
          .should()
          .dependOnClassesThat(
              resideInAPackage("com.streamarr.server..")
                  .and(
                      DescribedPredicate.not(
                          resideInAPackage("com.streamarr.server.properties.."))))
          .as(
              "Properties must not depend on any other project package, because every layer"
                  + " imports them");

  @ArchTest
  static final ArchRule repositoryMethodsMustNotUseQueryAnnotations =
      repositoryMethodsMustNotUseQueryAnnotations();

  @ArchTest
  static final ArchRule repositoryMethodsMustUseNamedEntityGraphs =
      noMethods()
          .that()
          .areDeclaredInClassesThat()
          .resideInAPackage("..repositories..")
          .should(
              have(
                  DescribedPredicate.describe(
                      "an @EntityGraph with a blank name or attributePaths",
                      method ->
                          method
                              .tryGetAnnotationOfType(EntityGraph.class)
                              .map(graph ->
                                  graph.value().isBlank() || graph.attributePaths().length > 0)
                              .orElse(false))))
          .because("Spring Data looks up a graph by name before falling back to attribute paths");

  // Hibernate binds java.time values to PgJDBC directly (application.yml), and PgJDBC cannot read
  // or write a ZonedDateTime. A persistent attribute holds an Instant instead.
  @ArchTest
  static final ArchRule entityAttributesMustNotBeZonedDateTime =
      entityAttributesMustNotBeZonedDateTime();

  // A media title's people, genres and studios are saved together so that every save inserts
  // them in the order CreditService defines; a direct caller could insert them in another order.
  @ArchTest
  static final ArchRule onlyCreditServiceMaySaveCredits = onlyCreditServiceMaySaveCredits();

  // Every write of a Profile share sits in ProfileShareLifecycle, so one class names every way a
  // share changes. The repository's reads stay open to every service.
  @ArchTest
  static final ArchRule onlyTheShareLifecycleMayWriteShares = onlyTheShareLifecycleMayWriteShares();

  // The Notifications module (ADR 0063) depends on no other domain's package, only on its own
  // events in the shared events package, its types in domain and the server's shared parts, and
  // reads no table it does not own. Other domains tell it what happened; it never asks them.
  @ArchTest
  static final ArchRule notificationsMustKeepToTheirOwnPackagesAndTable =
      notificationsMustKeepToTheirOwnPackagesAndTable();

  // The events that tell the Notifications module what happened, and their snapshots, sit below
  // every domain that publishes them (ADR 0063 §How the server builds it). They depend on nothing
  // of the module they feed.
  @ArchTest
  static final ArchRule notificationEventsMustNotDependOnTheNotificationsModule =
      notificationEventsMustNotDependOnTheNotificationsModule();

  // Every write of a manager invitation sits in ProfileManagerInvitationLifecycle, so one class
  // names every way it changes. The only other writer is the trigger that ends an invitation whose
  // party is deleted; whoever deletes a party ends its invitations here first.
  @ArchTest
  static final ArchRule onlyTheInvitationLifecycleMayWriteManagerInvitations =
      onlyTheInvitationLifecycleMayWriteManagerInvitations();

  // Every write of a direct grant sits in ProfileManagerLifecycle, so none goes unannounced to an
  // open list of managers. The database deletes the grants of a deleted Account or Profile.
  @ArchTest
  static final ArchRule onlyTheManagerLifecycleMayWriteGrants =
      onlyTheManagerLifecycleMayWriteGrants();

  // Authenticated Account-password checks share one throttle and timing contract. Login is exempt
  // because no authenticated Account exists yet.
  @ArchTest
  static final ArchRule accountPasswordMatchesMustUseVerifier =
      accountPasswordMatchesMustUseVerifier();

  // GraphQL adapts input to services; if a resolver could reach the encoder it could hash or
  // compare a password and own policy the services are supposed to own.
  @ArchTest
  static final ArchRule graphqlMustNotOwnPasswordPolicy = graphqlMustNotOwnPasswordPolicy();

  // Cedar is an implementation detail of the authorization module (ADR 0025): if any other
  // package could reach the engine or the native bridge it could assemble facts its own way.
  @ArchTest
  static final ArchRule onlyTheCedarPackageMayImportCedar =
      noClasses()
          .that()
          .resideOutsideOfPackage("..services.authorization.cedar..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("com.cedarpolicy..", "com.fizzed.jne..")
          .as("Only services.authorization.cedar may import Cedar or JNE");

  // The facade is the single decision point; only it and the engine implementation know the
  // decider interface.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @ArchTest
  static final ArchRule onlyTheFacadeMayKnowTheDecider =
      noClasses()
          .that()
          .doNotBelongToAnyOf(SecurityContextAuthorizationService.class)
          .and()
          .doNotHaveFullyQualifiedName(
              "com.streamarr.server.services.authorization.cedar.CedarAuthorizationDecider")
          .should()
          .dependOnClassesThat()
          .areAssignableTo(AuthorizationDecider.class)
          .as(
              "Only SecurityContextAuthorizationService and CedarAuthorizationDecider know"
                  + " AuthorizationDecider");

  // ADR 0024 package direction: services.identity → services.authorization → services.auth.
  // Authentication, sessions, token issuance, and credential verification never reach back into
  // authorization or identity; the authorization module never imports identity.
  @ArchTest
  static final ArchRule authMustNotDependOnAuthorizationOrIdentity =
      noClasses()
          .that()
          .resideInAPackage("..services.auth..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("..services.authorization..", "..services.identity..")
          .as("services.auth is the bottom of the identity stack");

  @ArchTest
  static final ArchRule authorizationMustNotDependOnIdentity =
      noClasses()
          .that()
          .resideInAPackage("..services.authorization..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("..services.identity..")
          .as("services.authorization decides; it never calls the identity workflows above it");

  // An instanceof test for Allowed reads a decision that could not be made as a refusal. A switch
  // names all three decisions, and isAllowed throws when there is none.
  @ArchTest
  static final ArchRule onlyAuthorizationMayTestForAnAllowedDecision =
      noClasses()
          .that()
          .resideOutsideOfPackage("..services.authorization..")
          .should(
              have(
                  DescribedPredicate.describe(
                      "an instanceof test for Decision.Allowed",
                      candidate ->
                          candidate.getInstanceofChecks().stream()
                              .anyMatch(check ->
                                  check.getRawType().isEquivalentTo(Decision.Allowed.class)))))
          .as("Only services.authorization may test a decision with instanceof Decision.Allowed");

  @Test
  @DisplayName(
      "Should reject an instanceof test for Allowed when a class outside authorization has it")
  void shouldRejectInstanceofTestForAllowedWhenClassOutsideAuthorizationHasIt() {
    var outsideAuthorization =
        new ClassFileImporter().importClasses(MissingDecisionReadAsRefusal.class);

    assertThatThrownBy(
            () -> onlyAuthorizationMayTestForAnAllowedDecision.check(outsideAuthorization))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining(MissingDecisionReadAsRefusal.class.getName());
  }

  private record MissingDecisionReadAsRefusal(Decision<?> decision) {

    boolean allowed() {
      return decision instanceof Decision.Allowed<?>;
    }
  }

  // Actions, checks, slices, and contributors stay inside the engine package so no caller can
  // name a Cedar action or supply its own authority facts.
  @ArchTest
  static final ArchRule cedarInternalsMustStayPackagePrivate =
      noClasses()
          .that()
          .resideInAPackage("..services.authorization.cedar..")
          .and()
          .doNotHaveSimpleName("CedarEngineSelfCheck")
          .and()
          .doNotHaveSimpleName("CedarEngineSelfCheckLauncher")
          .and()
          .doNotHaveSimpleName("CedarSelfCheckException")
          .and()
          .areTopLevelClasses()
          .should()
          .bePublic()
          .as("Cedar engine types are package-private; only the image self-check is public");

  // Library operations admit tasks through AdaptiveAdmission (ADR 0041). The limiter library stays
  // behind it, so its listener, which must complete exactly once, has one caller.
  @ArchTest
  static final ArchRule onlyTheConcurrencyPackageMayUseConcurrencyLimits =
      noClasses()
          .that()
          .resideOutsideOfPackage("..services.concurrency..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("com.netflix.concurrency.limits..")
          .as("Only services.concurrency may use Netflix concurrency-limits");

  // The server's NATS code accepts and returns only protobuf messages (ADR 0120).
  @ArchTest
  static final ArchRule onlyTheNatsPackageMayUseTheNatsClient =
      noClasses()
          .that()
          .resideOutsideOfPackage("..services.nats..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("io.nats..")
          .as("Only services.nats may use the NATS client");

  @Test
  @DisplayName("Should reject a NATS client dependency when code outside the NATS package uses one")
  void shouldRejectANatsClientDependencyWhenCodeOutsideTheNatsPackageUsesOne() {
    var outsideNatsPackage = new ClassFileImporter().importClasses(NatsClientDependency.class);

    assertThatThrownBy(() -> onlyTheNatsPackageMayUseTheNatsClient.check(outsideNatsPackage))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining(Connection.class.getName());
  }

  private record NatsClientDependency(Connection connection) {}

  // Server instances never watch folders. The library watcher reports file changes (ADR 0121).
  @ArchTest
  static final ArchRule serverInstancesMustNotWatchFolders =
      noClasses()
          .should()
          .dependOnClassesThat()
          .belongToAnyOf(WatchService.class)
          .orShould()
          .dependOnClassesThat()
          .resideInAPackage("io.methvin.watcher..")
          .as("Server instances never watch folders; the library watcher reports file changes");

  @Test
  @DisplayName("Should reject folder watching when server code opens a watch service")
  void shouldRejectFolderWatchingWhenServerCodeOpensAWatchService() {
    var folderWatching = new ClassFileImporter().importClasses(FolderWatching.class);

    assertThatThrownBy(() -> serverInstancesMustNotWatchFolders.check(folderWatching))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining(WatchService.class.getName());
  }

  private record FolderWatching(WatchService watchService) {}

  // Read models are named *Details (AccountInvitationDetails, SeasonDetails): they describe the
  // data a client shapes, not a rendered screen.
  @ArchTest
  static final ArchRule presentationDtosMustDescribeDetailsRatherThanViews =
      noClasses()
          .that(
              resideInAPackage("..graphql.dto..").or(resideInAPackage("..services..").and(RECORDS)))
          .should()
          .haveSimpleNameEndingWith("View")
          .as(
              "Presentation DTOs and service records are read models named *Details and must not"
                  + " use the View suffix");

  // A thread does not inherit the System actor binding of the thread that starts it, so a thread
  // that system work starts any other way names no actor, and its audited writes are rejected.
  @ArchTest
  static final ArchRule systemWorkMustStartThreadsThroughSystemWork =
      systemWorkMustStartThreadsThroughSystemWork();

  @ParameterizedTest
  @ValueSource(
      classes = {
        OrdinaryVirtualThreadStart.class,
        OrdinaryThreadBuilder.class,
        OrdinaryThreadConstructor.class,
        OrdinaryExecutorReference.class,
        OrdinaryFixedPool.class,
        DefaultAsyncExecutor.class,
        OrdinaryParallelStream.class,
        OrdinaryParallelStreamSwitch.class,
        CommonForkJoinPool.class,
        OrdinaryForkJoinPool.class,
        OrdinaryThreadPoolConstructor.class,
        OrdinaryScheduledPoolConstructor.class,
        DefaultDelayedExecutor.class,
        OrdinarySpringTaskExecutor.class,
        OrdinaryTimer.class
      })
  @DisplayName("Should reject a thread when system work starts it outside SystemWork")
  void shouldRejectThreadWhenSystemWorkStartsItOutsideSystemWork(Class<?> fixture) {
    var classes = new ClassFileImporter().importClasses(fixture);

    assertThat(
            systemWorkMustStartThreadsThroughSystemWork()
                .evaluate(classes)
                .getFailureReport()
                .getDetails())
        .anySatisfy(detail -> assertThat(detail).contains(fixture.getName()));
  }

  // Requests are not system work, so the rule leaves the threads they start alone.
  @Test
  @DisplayName("Should allow an ordinary thread when a request service starts it")
  void shouldAllowOrdinaryThreadWhenRequestServiceStartsIt() {
    var classes =
        new ClassFileImporter().importClasses(RequestServiceThreads.class, SystemWorkThreads.class);

    assertThat(
            systemWorkMustStartThreadsThroughSystemWork()
                .evaluate(classes)
                .getFailureReport()
                .getDetails())
        .isEmpty();
  }

  @Test
  @DisplayName("Should allow threads when system work starts them through SystemWork")
  void shouldAllowThreadsWhenSystemWorkStartsThemThroughSystemWork() {
    var classes = new ClassFileImporter().importClasses(SystemWorkThreads.class);

    assertThat(
            systemWorkMustStartThreadsThroughSystemWork()
                .evaluate(classes)
                .getFailureReport()
                .getDetails())
        .isEmpty();
  }

  @ArchTest
  @DisplayName("Should avoid Path display text when media metadata is processed")
  static void shouldAvoidPathDisplayTextWhenMediaMetadataIsProcessed(JavaClasses classes) {
    noClasses()
        .that()
        .areAssignableTo(MovieFileProcessor.class)
        .or()
        .areAssignableTo(SeriesFileProcessor.class)
        .should()
        .dependOnClassesThat()
        .areAssignableTo(Path.class)
        .as("Media metadata must derive text from the filepath URI, not Path display text")
        .check(classes);
  }

  @ArchTest
  @DisplayName("Should keep service domains acyclic when dependencies cross domain boundaries")
  static void shouldKeepServiceDomainsAcyclicWhenDependenciesCrossDomainBoundaries(
      JavaClasses classes) {
    serviceDomainsMustBeFreeOfCycles().check(classes);
  }

  @Test
  @DisplayName("Should reject service domain cycle when root service depends on subdomain")
  void shouldRejectServiceDomainCycleWhenRootServiceDependsOnSubdomain() {
    var cyclicServiceDomains =
        new ClassFileImporter()
            .importClasses(RootServiceCycleFixture.class, SubdomainServiceCycleFixture.class);
    var serviceDomainRule = serviceDomainsMustBeFreeOfCycles();

    assertThatThrownBy(() -> serviceDomainRule.check(cyclicServiceDomains))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Cycle detected");
  }

  @Test
  @DisplayName("Should reject a cycle when a streaming event reaches back into the root")
  void shouldRejectACycleWhenAStreamingEventReachesBackIntoTheRoot() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                RootStreamingCycleFixture.class,
                StreamingEventFixture.class,
                RootStreamingValueFixture.class);

    assertThatThrownBy(() -> streamingPackagesMustBeFreeOfCycles.check(classes))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Cycle detected");
  }

  @Test
  @DisplayName("Should reject a cycle when streaming siblings reach back through a nested package")
  void shouldRejectACycleWhenStreamingSiblingsReachBackThroughANestedPackage() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                RemoteStreamingCycleFixture.class,
                StreamingEventFixture.class,
                RemoteDependency.class,
                AllowedWorkerProtocolFixture.class);

    assertThatThrownBy(() -> streamingPackagesMustBeFreeOfCycles.check(classes))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Cycle detected");
  }

  @Test
  @DisplayName("Should allow streaming dependencies when they point from remote to events to root")
  void shouldAllowStreamingDependenciesWhenTheyPointFromRemoteToEventsToRoot() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                RemoteStreamingCycleFixture.class,
                StreamingEventFixture.class,
                RootStreamingValueFixture.class);

    streamingPackagesMustBeFreeOfCycles.check(classes);
  }

  @ArchTest
  @DisplayName("Should keep streaming packages acyclic when dependencies cross package boundaries")
  static void shouldKeepStreamingPackagesAcyclicWhenDependenciesCrossPackageBoundaries(
      JavaClasses classes) {
    assertThat(Slices.assignedFrom(STREAMING_SLICES).transform(classes))
        .extracting(slice -> slice.getNamePart(1))
        .contains(
            STREAMING_PACKAGE,
            "decision",
            "delivery",
            "events",
            "local",
            "playlist",
            "remote",
            "subtitle");

    streamingPackagesMustBeFreeOfCycles.check(classes);
  }

  @Test
  @DisplayName("Should reject authorization-module classes that bypass the facade")
  void shouldRejectAuthorizationModuleClassesThatBypassTheFacade() {
    var directDeciderDependency =
        new ClassFileImporter()
            .importClasses(DirectAuthorizationDeciderFixture.class, AuthorizationDecider.class);

    assertThat(
            onlyTheFacadeMayKnowTheDecider
                .allowEmptyShould(true)
                .evaluate(directDeciderDependency)
                .hasViolation())
        .isTrue();
  }

  @Test
  @DisplayName("Should reject an exceptions dependency when a domain type throws one")
  void shouldRejectExceptionsDependencyWhenDomainTypeThrowsOne() {
    var domain = new ClassFileImporter().importClasses(ExceptionsPackageDomainFixture.class);

    assertThat(domainMustNotDependOnOuterLayers.evaluate(domain).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(
                    ExceptionsPackageDomainFixture.class.getName(),
                    InvalidIdException.class.getName()));
  }

  @ArchTest
  @DisplayName(
      "Should keep the domain free of gRPC, Protobuf, Spring and scheduling when it calculates"
          + " encode features")
  static void shouldKeepTheDomainFreeOfRuntimeFrameworksWhenItCalculatesEncodeFeatures(
      JavaClasses classes) {
    assertThat(classes.contain(EncodeFormat.class)).isTrue();

    domainMustNotDependOnRuntimeFrameworks.check(classes);
  }

  static Stream<Arguments> runtimeFrameworkDomainDependencies() {
    return Stream.of(
        Arguments.of(GrpcDependency.class, ManagedChannel.class),
        Arguments.of(ProtobufDependency.class, ByteString.class),
        Arguments.of(SpringDependency.class, ApplicationContext.class),
        Arguments.of(SchedulingDependency.class, Scheduler.class));
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("runtimeFrameworkDomainDependencies")
  @DisplayName("Should reject a runtime framework dependency when a domain type uses one")
  void shouldRejectARuntimeFrameworkDependencyWhenADomainTypeUsesOne(
      Class<?> fixture, Class<?> framework) {
    var domain = new ClassFileImporter().importClasses(fixture);

    assertThat(
            domainMustNotDependOnRuntimeFrameworks.evaluate(domain).getFailureReport().getDetails())
        .anySatisfy(detail -> assertThat(detail).contains(fixture.getName(), framework.getName()));
  }

  @Test
  @DisplayName("Should reject a direct genre save when a service bypasses the credit service")
  void shouldRejectADirectGenreSaveWhenAServiceBypassesTheCreditService() {
    var directGenreSave = new ClassFileImporter().importClasses(DirectGenreServiceFixture.class);

    assertThatThrownBy(() -> onlyCreditServiceMaySaveCredits().check(directGenreSave))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("GenreService");
  }

  @Test
  @DisplayName("Should reject a direct share write when a service bypasses the share lifecycle")
  void shouldRejectADirectShareWriteWhenAServiceBypassesTheShareLifecycle() {
    var directShareWrite = new ClassFileImporter().importClasses(DirectShareWriteFixture.class);
    var rule = onlyTheShareLifecycleMayWriteShares();

    assertThatThrownBy(() -> rule.check(directShareWrite))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("tryEndActive");
  }

  @Test
  @DisplayName(
      "Should reject a Notifications class when it reads another domain's repository or table")
  void shouldRejectANotificationsClassWhenItReadsAnotherDomainsRepositoryOrTable() {
    var foreignShareRead = new ClassFileImporter().importClasses(ForeignShareReadFixture.class);
    var rule = notificationsMustKeepToTheirOwnPackagesAndTable();

    assertThatThrownBy(() -> rule.check(foreignShareRead))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("ProfileHouseholdShareRepository")
        .hasMessageContaining("PROFILE_HOUSEHOLD_SHARE");
  }

  @Test
  @DisplayName("Should reject a Notifications class when it hears another domain's event")
  void shouldRejectANotificationsClassWhenItHearsAnotherDomainsEvent() {
    var shareListener = new ClassFileImporter().importClasses(ShareChangeListenerFixture.class);
    var rule = notificationsMustKeepToTheirOwnPackagesAndTable();

    assertThatThrownBy(() -> rule.check(shareListener))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("ProfileShareChangedEvent");
  }

  @Test
  @DisplayName(
      "Should reject a notification event type when it depends on the Notifications module")
  void shouldRejectANotificationEventTypeWhenItDependsOnTheNotificationsModule() {
    var moduleBound = new ClassFileImporter().importClasses(ModuleBoundSnapshotFixture.class);
    var rule = notificationEventsMustNotDependOnTheNotificationsModule();

    assertThatThrownBy(() -> rule.check(moduleBound))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("NotificationKindCatalog");
  }

  @Test
  @DisplayName(
      "Should reject a direct invitation write when a service bypasses the invitation lifecycle")
  void shouldRejectADirectInvitationWriteWhenAServiceBypassesTheInvitationLifecycle() {
    var directInvitationWrite =
        new ClassFileImporter().importClasses(DirectManagerInvitationWriteFixture.class);
    var rule = onlyTheInvitationLifecycleMayWriteManagerInvitations();

    assertThatThrownBy(() -> rule.check(directInvitationWrite))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("tryCancelPending");
  }

  @Test
  @DisplayName("Should reject a direct grant write when a service bypasses the manager lifecycle")
  void shouldRejectADirectGrantWriteWhenAServiceBypassesTheManagerLifecycle() {
    var directGrantWrite =
        new ClassFileImporter().importClasses(DirectManagerGrantWriteFixture.class);
    var rule = onlyTheManagerLifecycleMayWriteGrants();

    assertThatThrownBy(() -> rule.check(directGrantWrite))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("tryRevokeDirectManagement");
  }

  @ParameterizedTest
  @ValueSource(
      classes = {
        ZonedDateTimeEntity.class,
        ZonedDateTimeMappedSuperclass.class,
        ZonedDateTimeEmbeddable.class
      })
  @DisplayName("Should reject a ZonedDateTime attribute when a persistent type declares one")
  void shouldRejectZonedDateTimeAttributeWhenPersistentTypeDeclaresOne(Class<?> fixture) {
    var persistentType = new ClassFileImporter().importClasses(fixture);
    var rule = entityAttributesMustNotBeZonedDateTime();

    assertThatThrownBy(() -> rule.check(persistentType))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("ZonedDateTime");
  }

  @Test
  @DisplayName("Should reject @Query annotations when repository methods use JPQL")
  void shouldRejectQueryAnnotationsWhenRepositoryMethodsUseJpql() {
    var repositoryWithQueryAnnotation =
        new ClassFileImporter().importClasses(RepositoryQueryFixture.class);
    var repositoryRule = repositoryMethodsMustNotUseQueryAnnotations();

    assertThatThrownBy(() -> repositoryRule.check(repositoryWithQueryAnnotation))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Query");
  }

  @Test
  @DisplayName("Should allow plain repository methods when no method uses an entity graph")
  void shouldAllowPlainRepositoryMethodsWhenNoMethodUsesAnEntityGraph() {
    var repository =
        new ClassFileImporter().importClasses(RepositoryQueryFixture.WithoutEntityGraphs.class);

    assertThat(repositoryMethodsMustUseNamedEntityGraphs.evaluate(repository).hasViolation())
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should reject entity graphs when a repository omits the name or sets attribute paths")
  void shouldRejectEntityGraphsWhenARepositoryOmitsTheNameOrSetsAttributePaths() {
    var repository = new ClassFileImporter().importClasses(RepositoryQueryFixture.class);

    assertThatThrownBy(() -> repositoryMethodsMustUseNamedEntityGraphs.check(repository))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("findWithUnnamedGraph")
        .hasMessageContaining("findWithNamedGraphAndAttributePaths");
  }

  @Test
  @DisplayName(
      "Should reject direct Account password matching when a service bypasses the verifier")
  void shouldRejectDirectAccountPasswordMatchingWhenServiceBypassesVerifier() {
    var directMatcher =
        new ClassFileImporter().importClasses(DirectAccountPasswordMatchFixture.class);
    var verifierRule = accountPasswordMatchesMustUseVerifier();

    assertThatThrownBy(() -> verifierRule.check(directMatcher))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("AccountPasswordVerifier");
  }

  @Test
  @DisplayName("Should reject direct Account password matching when a controller bypasses services")
  void shouldRejectDirectAccountPasswordMatchingWhenControllerBypassesServices() {
    var directMatcher =
        new ClassFileImporter().importClasses(DirectControllerAccountPasswordMatchFixture.class);
    var verifierRule = accountPasswordMatchesMustUseVerifier();

    assertThatThrownBy(() -> verifierRule.check(directMatcher))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("AccountPasswordVerifier");
  }

  @Test
  @DisplayName("Should reject password encoder dependencies when a resolver owns password policy")
  void shouldRejectPasswordEncoderDependenciesWhenResolverOwnsPasswordPolicy() {
    var encodingResolver =
        new ClassFileImporter().importClasses(PasswordEncodingResolverFixture.class);
    var graphqlRule = graphqlMustNotOwnPasswordPolicy();

    assertThatThrownBy(() -> graphqlRule.check(encodingResolver))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("password");
  }

  @ParameterizedTest
  @ValueSource(classes = {IncomingHttpServiceFixture.class, IncomingWebRequestServiceFixture.class})
  @DisplayName("Should reject request types when a service depends on an HTTP adapter")
  void shouldRejectRequestTypesWhenServiceDependsOnHttpAdapter(Class<?> fixture) {
    var services = new ClassFileImporter().importClasses(fixture);
    assertThatThrownBy(() -> servicesMustNotDependOnDrivingAdapterTypes.check(services))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("HTTP");
  }

  @Test
  @DisplayName("Should reject reactive types when a service returns a publisher")
  void shouldRejectReactiveTypesWhenServiceReturnsPublisher() {
    var services = new ClassFileImporter().importClasses(ReactiveServiceFixture.class);

    assertThat(
            reactiveTypesMustStayInGraphqlLayer.evaluate(services).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(ReactiveServiceFixture.class.getName(), Flux.class.getName()));
  }

  @Test
  @DisplayName("Should reject a project dependency when a properties type uses a domain type")
  void shouldRejectProjectDependencyWhenPropertiesTypeUsesDomainType() {
    var properties = new ClassFileImporter().importClasses(DomainDependentPropertiesFixture.class);

    assertThat(
            propertiesMustNotDependOnOtherProjectPackages
                .evaluate(properties)
                .getFailureReport()
                .getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(
                    DomainDependentPropertiesFixture.class.getName(), ImageSize.class.getName()));
  }

  @ParameterizedTest
  @ValueSource(classes = ProcessBuilderLaunch.class)
  @DisplayName("Should reject ProcessBuilder dependencies when server code launches a process")
  void shouldRejectProcessBuilderDependenciesWhenServerCodeLaunchesProcess(Class<?> fixture) {
    var classes = new ClassFileImporter().importClasses(fixture);

    assertThat(serverWorkerBoundary.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail).contains(fixture.getName(), ProcessBuilder.class.getName()));
  }

  @ParameterizedTest
  @ValueSource(
      classes = {
        RuntimeArrayCommand.class, RuntimeArrayEnvironment.class, RuntimeArrayDirectory.class,
        RuntimeStringCommand.class, RuntimeStringEnvironment.class, RuntimeStringDirectory.class,
        RuntimeMethodReference.class
      })
  @DisplayName("Should reject Runtime execution when server code launches a process")
  void shouldRejectRuntimeExecutionWhenServerCodeLaunchesProcess(Class<?> fixture) {
    var classes = new ClassFileImporter().importClasses(fixture);

    assertThat(serverWorkerBoundary.evaluate(classes).getFailureReport().getDetails())
        .singleElement()
        .satisfies(detail ->
            assertThat(detail).contains(fixture.getName(), Runtime.class.getName() + ".exec("));
  }

  @ParameterizedTest
  @MethodSource("executionDependencies")
  @DisplayName(
      "Should reject implementation dependencies when server code references execution types")
  void shouldRejectImplementationDependenciesWhenServerCodeReferencesExecutionTypes(
      Class<?> fixture, Class<?> executionType) {
    var classes = new ClassFileImporter().importClasses(fixture);

    assertThat(serverWorkerBoundary.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail -> assertThat(detail).contains(fixture.getName(), executionType.getName()));
  }

  @Test
  @DisplayName("Should allow protocol and runtime inspection when server code avoids execution")
  void shouldAllowProtocolAndRuntimeInspectionWhenServerCodeAvoidsExecution() {
    var classes =
        new ClassFileImporter()
            .importClasses(BenignRuntimeInspection.class, AllowedWorkerProtocolFixture.class);

    assertThat(serverWorkerBoundary.evaluate(classes).getFailureReport().getDetails()).isEmpty();
  }

  private static Stream<Arguments> executionDependencies() {
    return Stream.of(
        Arguments.of(ProcessBuilderReference.class, ProcessBuilder.class),
        Arguments.of(EngineDependency.class, EngineImplementationFixture.class),
        Arguments.of(ProbeDependency.class, ProbeImplementationFixture.class),
        Arguments.of(WorkerDependency.class, WorkerImplementationFixture.class));
  }

  private static ArchRule systemWorkMustStartThreadsThroughSystemWork() {
    return noClasses()
        .that()
        .resideInAnyPackage(
            "com.streamarr.server.services",
            "com.streamarr.server.services.artwork..",
            "com.streamarr.server.services.concurrency..",
            "com.streamarr.server.services.library..",
            "com.streamarr.server.config..")
        .should()
        .accessTargetWhere(new StartsThreadOutsideSystemWork())
        .as(
            "Scans, refreshes, their admission, artwork and scheduled tasks start"
                + " threads through SystemWork, so system work keeps the System actor on every"
                + " thread it starts");
  }

  private static final class StartsThreadOutsideSystemWork
      extends DescribedPredicate<JavaAccess<?>> {

    private static final String CONSTRUCTOR = "<init>";

    // Each source runs work on a thread that does not carry the System actor binding.
    private static final List<ThreadSource> THREAD_SOURCES =
        List.of(
            new ThreadSource(
                Thread.class,
                target ->
                    Set.of("ofVirtual", "ofPlatform", "startVirtualThread", CONSTRUCTOR)
                        .contains(target.getName())),
            new ThreadSource(
                Executors.class,
                target ->
                    target.getName().equals("defaultThreadFactory")
                        || (target.getName().startsWith("new")
                            && !takes(target, ThreadFactory.class))),
            new ThreadSource(
                Executor.class,
                target ->
                    target.getName().equals(CONSTRUCTOR) && !takes(target, ThreadFactory.class)),
            new ThreadSource(ForkJoinPool.class, target -> target.getName().equals("commonPool")),
            new ThreadSource(
                CompletableFuture.class,
                target ->
                    (target.getName().endsWith("Async")
                            || target.getName().equals("delayedExecutor"))
                        && !takes(target, Executor.class)),
            new ThreadSource(Collection.class, target -> target.getName().equals("parallelStream")),
            new ThreadSource(BaseStream.class, target -> target.getName().equals("parallel")),
            new ThreadSource(Timer.class, target -> target.getName().equals(CONSTRUCTOR)));

    private StartsThreadOutsideSystemWork() {
      super("start a thread outside SystemWork");
    }

    @Override
    public boolean test(JavaAccess<?> access) {
      if (!(access.getTarget() instanceof AccessTarget.CodeUnitAccessTarget target)) {
        return false;
      }

      return THREAD_SOURCES.stream().anyMatch(source -> source.startsThread(target));
    }

    private static boolean takes(AccessTarget.CodeUnitAccessTarget target, Class<?> type) {
      return target.getRawParameterTypes().stream().anyMatch(param -> param.isEquivalentTo(type));
    }

    private record ThreadSource(
        Class<?> owner, Predicate<AccessTarget.CodeUnitAccessTarget> startsThreadThrough) {

      boolean startsThread(AccessTarget.CodeUnitAccessTarget target) {
        return target.getOwner().isAssignableTo(owner) && startsThreadThrough.test(target);
      }
    }
  }

  private static ArchRule accountPasswordMatchesMustUseVerifier() {
    return noClasses()
        .that()
        .resideInAPackage("com.streamarr.server..")
        .and()
        .doNotBelongToAnyOf(
            AccountPasswordVerifier.class,
            LoginService.class,
            PasswordEncoderConfig.class,
            PasswordTimingEqualizer.class,
            ProfilePinVerifier.class)
        .should()
        .callMethodWhere(
            target(owner(assignableTo(PasswordEncoder.class)))
                .and(target(name("matches")))
                .and(target(rawParameterTypes(CharSequence.class, String.class))))
        .as(
            "Authenticated Account password checks must go through AccountPasswordVerifier; only"
                + " login, password-encoder composition, the timing equalizer, and the Profile"
                + " PIN verifier (distinct PROFILE_PIN target)"
                + " compare directly");
  }

  private static ArchRule graphqlMustNotOwnPasswordPolicy() {
    return noClasses()
        .that()
        .resideInAPackage("..graphql..")
        .should()
        .dependOnClassesThat()
        .areAssignableTo(PasswordEncoder.class)
        .as("GraphQL adapts input; services own password and PIN policy");
  }

  private static ArchRule entityAttributesMustNotBeZonedDateTime() {
    return noFields()
        .that()
        .areDeclaredInClassesThat(
            annotatedWith(Entity.class)
                .or(annotatedWith(MappedSuperclass.class))
                .or(annotatedWith(Embeddable.class)))
        .should()
        .haveRawType(ZonedDateTime.class)
        .as("Entity attributes must not be ZonedDateTime");
  }

  private static ArchRule repositoryMethodsMustNotUseQueryAnnotations() {
    return noMethods()
        .that()
        .areDeclaredInClassesThat()
        .resideInAPackage("..repositories..")
        .should()
        .beAnnotatedWith(Query.class)
        .as("Repository queries must use derived methods or jOOQ custom fragments");
  }

  private static ArchRule serviceDomainsMustBeFreeOfCycles() {
    return slices()
        .assignedFrom(new ServiceDomainSliceAssignment(SERVICES_PACKAGE))
        .should()
        .beFreeOfCycles()
        .as(
            "Service domains must form a directed acyclic graph — a cycle means neither domain"
                + " can be understood, tested, or extracted without the other, and it lets a"
                + " change in one silently reach back through the other");
  }

  private static ArchRule onlyTheShareLifecycleMayWriteShares() {
    return noClasses()
        .that()
        .doNotBelongToAnyOf(ProfileShareLifecycle.class)
        .should()
        .callMethodWhere(
            target(owner(assignableTo(ProfileHouseholdShareRepository.class)))
                .and(target(not(nameMatching("(find|exists|count|is|has|lock|rows|flush).*")))))
        .as("Only ProfileShareLifecycle may write Profile shares");
  }

  private static ArchRule notificationEventsMustNotDependOnTheNotificationsModule() {
    return noClasses()
        .that()
        .resideInAPackage("com.streamarr.server.services.events.notification..")
        .should()
        .dependOnClassesThat()
        .resideInAnyPackage(NOTIFICATIONS_MODULE)
        .as("The notification events depend on nothing of the Notifications module");
  }

  private static ArchRule notificationsMustKeepToTheirOwnPackagesAndTable() {
    var module = NOTIFICATIONS_MODULE;
    return classes()
        .that()
        .resideInAnyPackage(module)
        .should()
        .onlyDependOnClassesThat(
            resideOutsideOfPackage("com.streamarr.server..")
                .or(resideInAnyPackage(module))
                .or(
                    resideInAnyPackage(
                        "com.streamarr.server.services.events.notification..",
                        "com.streamarr.server.domain.notification..",
                        "com.streamarr.server.domain.pagination..",
                        "com.streamarr.server.services.pagination..",
                        "com.streamarr.server.services.mutation..",
                        "com.streamarr.server.services.authorization",
                        "com.streamarr.server.services.serversettings..",
                        "com.streamarr.server.services.audit.."))
                .or(
                    belongToAnyOf(
                        AuthenticatedIdentity.class,
                        Keyset.class,
                        JooqQueryHelper.class,
                        Notification.class,
                        NotificationRecord.class,
                        NotificationForm.class,
                        RequestResolution.class)))
        .as(
            "The Notifications module depends only on its own packages, its own events in the shared"
                + " events package, its types in domain and the server's shared parts, and reads only"
                + " its own table");
  }

  private static ArchRule onlyTheInvitationLifecycleMayWriteManagerInvitations() {
    return noClasses()
        .that()
        .doNotBelongToAnyOf(ProfileManagerInvitationLifecycle.class)
        .should()
        .callMethodWhere(
            target(owner(assignableTo(ProfileManagerInvitationRepository.class)))
                .and(target(not(nameMatching("(find|exists|count|is|has|lock|rows|flush).*")))))
        .as("Only ProfileManagerInvitationLifecycle may write manager invitations");
  }

  private static ArchRule onlyTheManagerLifecycleMayWriteGrants() {
    return noClasses()
        .that()
        .doNotBelongToAnyOf(ProfileManagerLifecycle.class)
        .should()
        .callMethodWhere(
            target(owner(assignableTo(ProfileManagerRepository.class)))
                .and(target(not(nameMatching("(find|exists|count|is|has|lock|rows|flush).*")))))
        .as("Only ProfileManagerLifecycle may write direct grants to manage a Profile");
  }

  private static ArchRule onlyCreditServiceMaySaveCredits() {
    return noClasses()
        .that()
        .doNotBelongToAnyOf(CreditService.class)
        .should()
        .dependOnClassesThat()
        .belongToAnyOf(PersonService.class, GenreService.class, CompanyService.class)
        .as("Only CreditService may save people, genres and studios");
  }
}
