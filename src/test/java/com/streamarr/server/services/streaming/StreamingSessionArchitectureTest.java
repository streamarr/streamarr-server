package com.streamarr.server.services.streaming;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.streamsession.SessionMedia;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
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
@DisplayName("Streaming Session Architecture Tests")
@AnalyzeClasses(
    packages = "com.streamarr.server.services.streaming",
    importOptions = ImportOption.DoNotIncludeTests.class)
class StreamingSessionArchitectureTest {

  private static final String ROOT = "com.streamarr.server.services.streaming";

  @ArchTest
  static final ArchRule sessionsMustUseRootContracts =
      noClasses()
          .that()
          .resideInAnyPackage(
              ROOT,
              ROOT + ".directplay..",
              ROOT + ".activestream..",
              ROOT + ".playbacksession..",
              ROOT + ".streamsession..",
              ROOT + ".probe..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(ROOT + ".subtitle..", ROOT + ".delivery..");

  private record DirectChoice(SessionMediaChooser chooser) {}

  private record SessionStart(SessionMedia.Chooser chooser) {}

  @Test
  @DisplayName(
      "Should reject a dependency on the subtitle implementation when a session chooses media")
  void shouldRejectADependencyOnTheSubtitleImplementationWhenASessionChoosesMedia() {
    var classes =
        new ClassFileImporter().importClasses(DirectChoice.class, SessionMediaChooser.class);

    assertThat(sessionsMustUseRootContracts.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail)
                .contains(DirectChoice.class.getName(), SessionMediaChooser.class.getName()));
  }

  @Test
  @DisplayName(
      "Should allow a session to choose media when the subtitle service implements its contract")
  void shouldAllowASessionToChooseMediaWhenTheSubtitleServiceImplementsItsContract() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                SessionStart.class, SessionMedia.Chooser.class, SessionMediaChooser.class);

    sessionsMustUseRootContracts.check(classes);
  }

  private record DirectDelivery(HeldSegmentRequests held, SegmentDeliveryCoordinator cleanup) {}

  private record SessionDelivery(HeldRequestQuery held, SessionDeliveryCleanup cleanup) {}

  @ParameterizedTest
  @ValueSource(classes = {HeldSegmentRequests.class, SegmentDeliveryCoordinator.class})
  @DisplayName("Should reject a delivery implementation when a session depends on it directly")
  void shouldRejectADeliveryImplementationWhenASessionDependsOnItDirectly(Class<?> implementation) {
    var classes = new ClassFileImporter().importClasses(DirectDelivery.class, implementation);

    assertThat(sessionsMustUseRootContracts.evaluate(classes).getFailureReport().getDetails())
        .anySatisfy(detail ->
            assertThat(detail).contains(DirectDelivery.class.getName(), implementation.getName()));
  }

  @Test
  @DisplayName(
      "Should allow delivery services when a session uses the held request and cleanup contracts")
  void shouldAllowDeliveryServicesWhenASessionUsesTheHeldRequestAndCleanupContracts() {
    var classes =
        new ClassFileImporter()
            .importClasses(
                SessionDelivery.class,
                HeldRequestQuery.class,
                SessionDeliveryCleanup.class,
                HeldSegmentRequests.class,
                SegmentDeliveryCoordinator.class);

    sessionsMustUseRootContracts.check(classes);
  }
}
