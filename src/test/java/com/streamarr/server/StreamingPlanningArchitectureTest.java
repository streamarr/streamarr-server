package com.streamarr.server;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleName;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.decision.architecturefixture.DecisionFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;
import com.streamarr.server.services.streaming.playlist.architecturefixture.PlaylistFixture;
import com.streamarr.server.services.streaming.remote.architecturefixture.AllowedWorkerProtocolFixture;
import com.streamarr.server.services.streaming.segment.architecturefixture.SegmentFixture;
import com.streamarr.server.services.streaming.streamcopy.architecturefixture.StreamCopyFixture;
import com.streamarr.server.services.streaming.streamsession.architecturefixture.UsesJobAttemptControl;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Streaming Planning Architecture Tests")
@AnalyzeClasses(
    packages = "com.streamarr.server",
    importOptions = ImportOption.DoNotIncludeTests.class)
class StreamingPlanningArchitectureTest {

  private static final String DECISION = "com.streamarr.server.services.streaming.decision..";
  private static final String PLAYLIST = "com.streamarr.server.services.streaming.playlist..";
  private static final String SEGMENT = "com.streamarr.server.services.streaming.segment..";
  private static final String STREAM_COPY = "com.streamarr.server.services.streaming.streamcopy..";
  private static final String STREAM_SESSION =
      "com.streamarr.server.services.streaming.streamsession";

  @ArchTest
  static final ArchRule decisionsAndPlaylistsCannotReachRemoteWorkers =
      noClasses()
          .that()
          .resideInAnyPackage(DECISION, PLAYLIST, SEGMENT, STREAM_COPY)
          .should()
          .transitivelyDependOnClassesThat()
          .resideInAPackage("com.streamarr.server.services.streaming.remote..");

  @ArchTest
  static final ArchRule playlistsCannotDependOnDecisions =
      noClasses()
          .that()
          .resideInAnyPackage(PLAYLIST, SEGMENT, STREAM_COPY)
          .should()
          .dependOnClassesThat()
          .resideInAPackage(DECISION);

  @ArchTest
  static final ArchRule decisionsCannotStartOrStopJobAttempts =
      cannotStartOrStopJobAttempts(resideInAPackage(DECISION));

  // A rule of its own, because a rule that matches no class fails: it notices a rename or a move.
  @ArchTest
  static final ArchRule startDeciderCannotStartOrStopJobAttempts =
      cannotStartOrStopJobAttempts(
          belongTo(resideInAPackage(STREAM_SESSION).and(simpleName("StartDecider"))));

  // Transitive, so that no helper, implementation or wider interface gets around the rule.
  private static ArchRule cannotStartOrStopJobAttempts(
      DescribedPredicate<JavaClass> choosesFormat) {
    return noClasses()
        .that(choosesFormat)
        .should()
        .transitivelyDependOnClassesThat()
        .areAssignableTo(JobAttemptControl.class)
        .because(
            "a class that chooses a format does not depend on the interface that starts and stops job attempts");
  }

  @ParameterizedTest
  @ValueSource(
      classes = {
        DecisionFixture.ThroughEvent.class,
        PlaylistFixture.ThroughEvent.class,
        SegmentFixture.ThroughEvent.class,
        StreamCopyFixture.ThroughEvent.class
      })
  @DisplayName(
      "Should reject an indirect worker dependency when planning code reaches a remote adapter through an event")
  void shouldRejectAnIndirectWorkerDependencyWhenPlanningCodeReachesARemoteAdapterThroughAnEvent(
      Class<?> origin) {
    var classes =
        new ClassFileImporter()
            .importClasses(origin, RemoteDependency.class, AllowedWorkerProtocolFixture.class);

    assertThat(
            decisionsAndPlaylistsCannotReachRemoteWorkers
                .evaluate(classes)
                .getFailureReport()
                .getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(
                    origin.getName(),
                    RemoteDependency.class.getName(),
                    AllowedWorkerProtocolFixture.class.getName()));
  }

  @ParameterizedTest
  @ValueSource(
      classes = {
        PlaylistFixture.ReverseDependency.class,
        SegmentFixture.ReverseDependency.class,
        StreamCopyFixture.ReverseDependency.class
      })
  @DisplayName(
      "Should reject a reverse dependency when a playlist, segment or stream copy uses a decision")
  void shouldRejectAReverseDependencyWhenAPlaylistSegmentOrStreamCopyUsesADecision(
      Class<?> origin) {
    var classes = new ClassFileImporter().importClasses(origin, DecisionFixture.class);

    assertThat(playlistsCannotDependOnDecisions.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail).contains(origin.getName(), DecisionFixture.class.getName()));
  }

  @Test
  @DisplayName("Should allow a decision to use playlist calculations when they use a domain format")
  void shouldAllowADecisionToUsePlaylistCalculationsWhenTheyUseADomainFormat() {
    var classes =
        new ClassFileImporter()
            .importClasses(DecisionFixture.class, PlaylistFixture.class, EncodeFormat.class);

    decisionsAndPlaylistsCannotReachRemoteWorkers.check(classes);
    playlistsCannotDependOnDecisions.check(classes);
  }

  @ParameterizedTest
  @ValueSource(
      classes = {
        DecisionFixture.ReceivesJobAttemptControl.class,
        DecisionFixture.ReceivesAWiderInterface.class
      })
  @DisplayName("Should reject a decision when it receives what starts and stops job attempts")
  void shouldRejectADecisionWhenItReceivesWhatStartsAndStopsJobAttempts(Class<?> origin) {
    var classes = new ClassFileImporter().importClasses(origin);

    assertThat(
            decisionsCannotStartOrStopJobAttempts.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail -> assertThat(detail).contains(origin.getName()));
  }

  @Test
  @DisplayName(
      "Should reject a decision when it reaches what starts and stops job attempts through another class")
  void shouldRejectADecisionWhenItReachesWhatStartsAndStopsJobAttemptsThroughAnotherClass() {
    var origin = DecisionFixture.ReachesJobAttemptControl.class;
    var classes = new ClassFileImporter().importClasses(origin, UsesJobAttemptControl.class);

    assertThat(
            decisionsCannotStartOrStopJobAttempts.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(
                    origin.getName(),
                    UsesJobAttemptControl.class.getName(),
                    JobAttemptControl.class.getName()));
  }

  @Test
  @DisplayName("Should allow a decision to ask the connected workers when it receives only them")
  void shouldAllowADecisionToAskTheConnectedWorkersWhenItReceivesOnlyThem() {
    var classes =
        new ClassFileImporter().importClasses(DecisionFixture.ReceivesConnectedWorkers.class);

    decisionsCannotStartOrStopJobAttempts.check(classes);
  }
}
