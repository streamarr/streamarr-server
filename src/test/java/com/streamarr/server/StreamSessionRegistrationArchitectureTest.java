package com.streamarr.server;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.signed.StreamSessionRestarts;
import com.streamarr.server.services.streaming.streamsession.HlsStreamingService;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Registration Architecture Tests")
@AnalyzeClasses(
    packages = "com.streamarr.server",
    importOptions = ImportOption.DoNotIncludeTests.class)
class StreamSessionRegistrationArchitectureTest {

  private static final String ID = UUID.class.getName();
  private static final List<String> LOOK_UPS_BY_IDENTIFIER =
      List.of(
          RuntimeStreamSessionRegistry.class.getName() + ".findById(" + ID + ")",
          StreamingService.class.getName() + ".findSession(" + ID + ")");
  private static final List<String> NEW_REGISTRATIONS_OF_AN_IDENTIFIER =
      List.of(
          StreamSessionRegistration.class.getName() + ".forStartOf(" + ID + ")",
          StreamSessionRegistration.class.getName() + ".<init>(" + ID + ", " + ID + ")");

  // Each receives the identifier from a client: in a stream URL, a mutation or a timeline report.
  @ArchTest
  static final ArchRule onlyTheEdgesFindAStreamSessionByItsIdentifier =
      noClasses()
          .that()
          .doNotBelongToAnyOf(
              HlsStreamingService.class,
              StreamSessionRestarts.class,
              SessionProgressService.class,
              StreamingService.class)
          .should()
          .accessTargetWhere(
              accessOf("finds a stream session by its identifier", LOOK_UPS_BY_IDENTIFIER));

  @ArchTest
  static final ArchRule onlyARestartRegistersAnIdentifierAgain =
      noClasses()
          .that()
          .doNotHaveFullyQualifiedName(StreamSessionRegistration.class.getName())
          .and()
          .doNotHaveFullyQualifiedName(
              StreamSessionRestarts.class.getPackageName() + ".StreamSessionReplay")
          .should()
          .accessTargetWhere(
              accessOf(
                  "makes a registration for an identifier", NEW_REGISTRATIONS_OF_AN_IDENTIFIER));

  @Test
  @DisplayName("Should reject a look-up by identifier when it is outside the edges")
  void shouldRejectALookUpByIdentifierWhenItIsOutsideTheEdges() {
    var details = violations(onlyTheEdgesFindAStreamSessionByItsIdentifier);

    assertThat(details)
        .anySatisfy(detail -> assertThat(detail).contains(EndsByIdentifier.class.getName()))
        .anySatisfy(detail -> assertThat(detail).contains(FindsByReference.class.getName()));
  }

  @Test
  @DisplayName("Should reject a new registration of an identifier when no restart makes it")
  void shouldRejectANewRegistrationOfAnIdentifierWhenNoRestartMakesIt() {
    var details = violations(onlyARestartRegistersAnIdentifierAgain);

    assertThat(details).singleElement().asString().contains(InventsARegistration.class.getName());
  }

  private static DescribedPredicate<JavaAccess<?>> accessOf(
      String description, List<String> members) {
    return describe(description, access -> members.contains(access.getTarget().getFullName()));
  }

  private static List<String> violations(ArchRule rule) {
    var classes =
        new ClassFileImporter()
            .importClasses(
                EndsByIdentifier.class, FindsByReference.class, InventsARegistration.class);
    return rule.evaluate(classes).getFailureReport().getDetails();
  }

  private record EndsByIdentifier(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams
          .findSession(streamSessionId)
          .ifPresent(session -> streams.destroySession(session.getRegistration()));
    }
  }

  private record FindsByReference(RuntimeStreamSessionRegistry registry) {
    Function<UUID, Optional<?>> lookUp() {
      return registry::findById;
    }
  }

  private record InventsARegistration(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams.destroySession(StreamSessionRegistration.forStartOf(streamSessionId));
    }
  }
}
