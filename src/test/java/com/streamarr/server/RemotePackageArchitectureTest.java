package com.streamarr.server;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.remote.FakeSegmentUploadSessions;
import com.streamarr.server.services.streaming.remote.RemoteSessionFixture;
import com.streamarr.server.services.streaming.remote.RemoteSessionFixture.ProbeDependency;
import com.streamarr.server.services.streaming.remote.RemoteSessionFixture.VariantDependency;
import com.streamarr.server.services.streaming.remote.RemoteSubtitleExtractor;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessionServerConfiguration;
import com.streamarr.server.services.streaming.remote.WorkerSessionWiringFixture;
import com.streamarr.server.services.streaming.remote.WorkerSessionWiringFixture.AttemptsReach;
import com.streamarr.server.services.streaming.remote.WorkerSessionWiringFixture.PlacementReach;
import com.streamarr.server.services.streaming.remote.WorkerSessionWiringFixture.RoutesReach;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.probe.architecturefixture.ProbeUsingVariant;
import com.streamarr.server.services.streaming.remote.protocol.RemoteMediaSourceMapper;
import com.streamarr.server.services.streaming.remote.protocol.architecturefixture.ProtocolBackEdge;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportObserver;
import com.streamarr.server.services.streaming.remote.subtitle.architecturefixture.SubtitleSessionBackEdge;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadSessions;
import com.streamarr.server.services.streaming.remote.upload.architecturefixture.UploadSessionBackEdge;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.remote.variant.architecturefixture.VariantUsingProbe;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.dependencies.Slices;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Remote Worker Package Architecture Tests")
@AnalyzeClasses(
    packagesOf = WorkerSessionServer.class,
    importOptions = ImportOption.DoNotIncludeTests.class)
class RemotePackageArchitectureTest {

  private static final String REMOTE = "com.streamarr.server.services.streaming.remote";
  private static final String PROTOCOL = REMOTE + ".protocol..";
  private static final ServiceDomainSliceAssignment PACKAGES =
      new ServiceDomainSliceAssignment(REMOTE);
  private static final ArchRule acyclicRemotePackages =
      slices().assignedFrom(PACKAGES).should().beFreeOfCycles();
  private static final ArchRule testsCannotReachTheWorkerSessionWiring =
      noClasses()
          .should()
          .dependOnClassesThat()
          .haveNameMatching(
              Pattern.quote(REMOTE + ".")
                  + "(LiveWorkerConnectionRegistry|WorkerPlacement|PlaybackControl|WorkerProbes"
                  + "|JobAttemptEvents|WorkerUploads|WorkerSubtitleReports|WorkerSessionEvents"
                  + "|WorkerSessionGrpcService\\$Routes|JobAttempts|ActiveJobAttempt"
                  + "|JobAttemptRoute|WorkerConnection|WorkerCommands|ProbeAttempts"
                  + "|WorkerCapacityMeters)(\\$.*)?");

  @ArchTest
  static final ArchRule protocolCannotDependOnAdapters =
      noClasses()
          .that()
          .resideInAPackage(PROTOCOL)
          .should()
          .dependOnClassesThat(
              resideInAPackage(REMOTE + "..").and(resideOutsideOfPackage(PROTOCOL)));

  @ArchTest
  static final ArchRule remoteCannotDependOnVariant = noRemoteDependencyOn(REMOTE + ".variant..");

  @ArchTest
  static final ArchRule remoteCannotDependOnProbe = noRemoteDependencyOn(REMOTE + ".probe..");

  @ArchTest
  static final ArchRule subtitleReportsCanOnlyUseRemoteProtocol =
      onlyProtocolOutside(REMOTE + ".subtitle..");

  @ArchTest
  static final ArchRule uploadsCanOnlyUseRemoteProtocol = onlyProtocolOutside(REMOTE + ".upload..");

  private static ArchRule onlyProtocolOutside(String adapter) {
    return noClasses()
        .that()
        .resideInAPackage(adapter)
        .should()
        .dependOnClassesThat(
            resideInAPackage(REMOTE + "..")
                .and(resideOutsideOfPackage(adapter))
                .and(resideOutsideOfPackage(PROTOCOL)));
  }

  private static ArchRule noRemoteDependencyOn(String adapter) {
    return noClasses()
        .that()
        .resideInAPackage(REMOTE + "..")
        .and()
        .resideOutsideOfPackage(adapter)
        .should()
        .dependOnClassesThat()
        .resideInAPackage(adapter);
  }

  @ArchTest
  @DisplayName("Should keep remote packages acyclic when adapters depend on each other")
  static void shouldKeepRemotePackagesAcyclicWhenAdaptersDependOnEachOther(JavaClasses classes) {
    assertThat(Slices.assignedFrom(PACKAGES).transform(classes))
        .extracting(slice -> slice.getNamePart(1))
        .contains(REMOTE, "protocol", "variant", "probe", "subtitle", "upload");

    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName(
      "Should reject a cycle when nested protocol code reaches back into the worker session")
  void shouldRejectACycleWhenNestedProtocolCodeReachesBackIntoTheWorkerSession() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                RemoteSessionFixture.class, ProtocolBackEdge.class, WorkerSessions.class);

    assertThat(acyclicRemotePackages.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(
                        "Cycle detected",
                        RemoteSessionFixture.class.getName(),
                        ProtocolBackEdge.class.getName()));
  }

  @Test
  @DisplayName("Should reject a protocol dependency on the worker session when there is no cycle")
  void shouldRejectAProtocolDependencyOnTheWorkerSessionWhenThereIsNoCycle() {
    var classes =
        new ClassFileImporter().importClasses(ProtocolBackEdge.class, WorkerSessions.class);

    assertThat(protocolCannotDependOnAdapters.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(ProtocolBackEdge.class.getName(), WorkerSessions.class.getName()));
  }

  @ParameterizedTest
  @ValueSource(classes = {VariantDependency.class, ProbeUsingVariant.class})
  @DisplayName(
      "Should reject a dependency on variant execution when the session or probe references it")
  void shouldRejectADependencyOnVariantExecutionWhenTheSessionOrProbeReferencesIt(Class<?> origin) {
    var classes = new ClassFileImporter().importClasses(origin, RemoteTranscodeExecutor.class);

    assertThat(remoteCannotDependOnVariant.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(origin.getName(), RemoteTranscodeExecutor.class.getName()));
  }

  @ParameterizedTest
  @ValueSource(classes = {ProbeDependency.class, VariantUsingProbe.class})
  @DisplayName(
      "Should reject a dependency on probing when the session or variant executor references it")
  void shouldRejectADependencyOnProbingWhenTheSessionOrVariantExecutorReferencesIt(
      Class<?> origin) {
    var classes = new ClassFileImporter().importClasses(origin, RemoteFfprobeService.class);

    assertThat(remoteCannotDependOnProbe.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(origin.getName(), RemoteFfprobeService.class.getName()));
  }

  @ParameterizedTest
  @ValueSource(classes = {WorkerSessions.class, SegmentUploadCalls.class})
  @DisplayName(
      "Should reject a subtitle report dependency when it reaches into the session or uploads")
  void shouldRejectASubtitleReportDependencyWhenItReachesIntoTheSessionOrUploads(Class<?> target) {
    var classes = new ClassFileImporter().importClasses(SubtitleSessionBackEdge.class, target);

    assertThat(
            subtitleReportsCanOnlyUseRemoteProtocol
                .evaluate(classes)
                .getFailureReport()
                .getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(SubtitleSessionBackEdge.class.getName(), target.getName()));
  }

  @ParameterizedTest
  @ValueSource(classes = {WorkerSessions.class, SubtitleReportObserver.class})
  @DisplayName(
      "Should reject an upload dependency when it reaches into the session or subtitle reports")
  void shouldRejectAnUploadDependencyWhenItReachesIntoTheSessionOrSubtitleReports(Class<?> target) {
    var classes = new ClassFileImporter().importClasses(UploadSessionBackEdge.class, target);

    assertThat(uploadsCanOnlyUseRemoteProtocol.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(UploadSessionBackEdge.class.getName(), target.getName()));
  }

  @Test
  @DisplayName(
      "Should allow a worker session to supply upload authority when it uses the upload contract")
  void shouldAllowAWorkerSessionToSupplyUploadAuthorityWhenItUsesTheUploadContract() {
    var classes =
        new ClassFileImporter()
            .importClasses(FakeSegmentUploadSessions.class, SegmentUploadSessions.class);

    uploadsCanOnlyUseRemoteProtocol.check(classes);
    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName("Should allow subtitle report limits when the worker session configures them")
  void shouldAllowSubtitleReportLimitsWhenTheWorkerSessionConfiguresThem() {
    var classes =
        new ClassFileImporter()
            .importClasses(WorkerSessionServerConfiguration.class, SubtitleReportLimits.class);

    subtitleReportsCanOnlyUseRemoteProtocol.check(classes);
    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName("Should allow dispatch when the probe service calls the worker session")
  void shouldAllowDispatchWhenTheProbeServiceCallsTheWorkerSession() {
    var classes =
        new ClassFileImporter().importClasses(RemoteFfprobeService.class, WorkerSessions.class);

    remoteCannotDependOnProbe.check(classes);
    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName("Should allow dispatch when the variant executor calls the worker session")
  void shouldAllowDispatchWhenTheVariantExecutorCallsTheWorkerSession() {
    var classes =
        new ClassFileImporter().importClasses(RemoteTranscodeExecutor.class, WorkerSessions.class);

    remoteCannotDependOnVariant.check(classes);
    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName("Should allow a remote adapter to use protocol code when it maps a media source")
  void shouldAllowARemoteAdapterToUseProtocolCodeWhenItMapsAMediaSource() {
    var classes =
        new ClassFileImporter()
            .importClasses(RemoteSubtitleExtractor.class, RemoteMediaSourceMapper.class);

    protocolCannotDependOnAdapters.check(classes);
    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName(
      "Should keep tests out of the worker session wiring when the test classes are checked")
  void shouldKeepTestsOutOfTheWorkerSessionWiringWhenTheTestClassesAreChecked() {
    var tests =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.ONLY_INCLUDE_TESTS)
            .importPackages("com.streamarr");

    testsCannotReachTheWorkerSessionWiring.check(
        tests.that(not(belongToAnyOf(WorkerSessionWiringFixture.class))));
  }

  static Stream<Arguments> wiringReaches() {
    return Stream.of(
        Arguments.of(PlacementReach.class, REMOTE + ".WorkerPlacement"),
        Arguments.of(RoutesReach.class, REMOTE + ".WorkerSessionGrpcService$Routes"),
        Arguments.of(AttemptsReach.class, REMOTE + ".JobAttempts"));
  }

  @ParameterizedTest
  @MethodSource("wiringReaches")
  @DisplayName(
      "Should reject a test dependency on the worker session wiring when a test names a"
          + " collaborator")
  void shouldRejectATestDependencyOnTheWorkerSessionWiringWhenATestNamesACollaborator(
      Class<?> origin, String collaborator) {
    var classes = new ClassFileImporter().importClasses(origin);

    assertThat(
            testsCannotReachTheWorkerSessionWiring
                .evaluate(classes)
                .getFailureReport()
                .getDetails())
        .anySatisfy(detail -> assertThat(detail).contains(origin.getName(), collaborator));
  }
}
