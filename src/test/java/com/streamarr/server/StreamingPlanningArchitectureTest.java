package com.streamarr.server;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.decision.architecturefixture.DecisionFixture;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.playlist.architecturefixture.PlaylistFixture;
import com.streamarr.server.services.streaming.remote.architecturefixture.AllowedWorkerProtocolFixture;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.streamcopy.VideoCopyBandwidth;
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

  private static final DescribedPredicate<JavaClass> BELOW_DECISIONS =
      resideInAnyPackage(PLAYLIST, SEGMENT, STREAM_COPY);
  private static final DescribedPredicate<JavaClass> PLANNING_PACKAGES =
      BELOW_DECISIONS.or(resideInAPackage(DECISION));

  @ArchTest
  static final ArchRule decisionsAndPlaylistsCannotReachRemoteWorkers =
      noClasses()
          .that(PLANNING_PACKAGES)
          .should()
          .transitivelyDependOnClassesThat()
          .resideInAPackage("com.streamarr.server.services.streaming.remote..");

  @ArchTest
  static final ArchRule playlistsCannotDependOnDecisions =
      noClasses().that(BELOW_DECISIONS).should().dependOnClassesThat().resideInAPackage(DECISION);

  @ParameterizedTest
  @ValueSource(
      classes = {
        TranscodeDecisionService.class,
        HlsPlaylistService.class,
        MediaSegmentTimelines.class,
        VideoCopyBandwidth.class
      })
  @DisplayName("Should apply the remote worker rule to a class when it plans a stream session")
  void shouldApplyTheRemoteWorkerRuleToAClassWhenItPlansAStreamSession(Class<?> type) {
    assertThat(PLANNING_PACKAGES.test(new ClassFileImporter().importClass(type)))
        .as("the rule applies to %s", type.getName())
        .isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      classes = {HlsPlaylistService.class, MediaSegmentTimelines.class, VideoCopyBandwidth.class})
  @DisplayName("Should apply the decision rule to a class when it holds playlist calculations")
  void shouldApplyTheDecisionRuleToAClassWhenItHoldsPlaylistCalculations(Class<?> type) {
    assertThat(BELOW_DECISIONS.test(new ClassFileImporter().importClass(type)))
        .as("the rule applies to %s", type.getName())
        .isTrue();
  }

  @ParameterizedTest
  @ValueSource(classes = {DecisionFixture.ThroughEvent.class, PlaylistFixture.ThroughEvent.class})
  @DisplayName(
      "Should reject an indirect worker dependency when a decision or playlist reaches a remote adapter through an event")
  void
      shouldRejectAnIndirectWorkerDependencyWhenADecisionOrPlaylistReachesARemoteAdapterThroughAnEvent(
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

  @Test
  @DisplayName("Should reject a reverse dependency when a playlist uses a decision")
  void shouldRejectAReverseDependencyWhenAPlaylistUsesADecision() {
    var classes =
        new ClassFileImporter()
            .importClasses(PlaylistFixture.ReverseDependency.class, DecisionFixture.class);

    assertThat(playlistsCannotDependOnDecisions.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(
                    PlaylistFixture.ReverseDependency.class.getName(),
                    DecisionFixture.class.getName()));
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
}
