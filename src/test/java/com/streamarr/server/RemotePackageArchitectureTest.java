package com.streamarr.server;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.remote.RemoteSessionFixture;
import com.streamarr.server.services.streaming.remote.RemoteSessionFixture.VariantDependency;
import com.streamarr.server.services.streaming.remote.RemoteSubtitleExtractor;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.protocol.RemoteMediaSourceMapper;
import com.streamarr.server.services.streaming.remote.protocol.architecturefixture.ProtocolBackEdge;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.dependencies.Slices;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
        .contains(REMOTE, "protocol", "variant");

    acyclicRemotePackages.check(classes);
  }

  @Test
  @DisplayName(
      "Should reject a cycle when nested protocol code reaches back into the worker session")
  void shouldRejectACycleWhenNestedProtocolCodeReachesBackIntoTheWorkerSession() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                RemoteSessionFixture.class, ProtocolBackEdge.class, WorkerSessionServer.class);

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
        new ClassFileImporter().importClasses(ProtocolBackEdge.class, WorkerSessionServer.class);

    assertThat(protocolCannotDependOnAdapters.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(
                        ProtocolBackEdge.class.getName(), WorkerSessionServer.class.getName()));
  }

  @Test
  @DisplayName("Should reject a dependency on the executor when the worker session references it")
  void shouldRejectADependencyOnTheExecutorWhenTheWorkerSessionReferencesIt() {
    var classes =
        new ClassFileImporter()
            .importClasses(VariantDependency.class, RemoteTranscodeExecutor.class);

    assertThat(remoteCannotDependOnVariant.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains(
                        VariantDependency.class.getName(),
                        RemoteTranscodeExecutor.class.getName()));
  }

  @Test
  @DisplayName("Should allow dispatch when the variant executor calls the worker session")
  void shouldAllowDispatchWhenTheVariantExecutorCallsTheWorkerSession() {
    var classes =
        new ClassFileImporter()
            .importClasses(RemoteTranscodeExecutor.class, WorkerSessionServer.class);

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
}
