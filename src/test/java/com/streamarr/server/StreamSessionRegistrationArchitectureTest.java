package com.streamarr.server;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.controllers.StreamController;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.signed.StreamSessionRestarts;
import com.streamarr.server.services.streaming.streamsession.HlsStreamingService;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Registration Architecture Tests")
@AnalyzeClasses(
    packages = "com.streamarr.server",
    importOptions = ImportOption.DoNotIncludeTests.class)
class StreamSessionRegistrationArchitectureTest {

  // Each of the first three receives the identifier from a client: in a stream URL, a mutation or a
  // timeline report. The others are the look-up itself: StreamingService finds a registration
  // through it, and the registry implements it.
  @ArchTest
  static final ArchRule onlyTheEdgesFindAStreamSessionByItsIdentifier =
      noClasses()
          .that()
          .doNotBelongToAnyOf(
              HlsStreamingService.class,
              StreamSessionRestarts.class,
              SessionProgressService.class,
              StreamingService.class,
              InMemoryStreamSessionRegistry.class)
          .should()
          .accessTargetWhere(
              describe(
                  "finds a stream session by its identifier",
                  access -> takesAnIdentifier(access.getTarget())))
          .because(
              "a later start has the same identifier (ADR 0129): keep the registration and use"
                  + " find(registration) or findSession(registration)");

  @ArchTest
  static final ArchRule onlyAStreamRequestAsksAsThePlayer =
      noClasses()
          .that()
          .doNotBelongToAnyOf(StreamController.class)
          .should()
          .accessTargetWhere(
              describe(
                  "asks for a stream session as its player",
                  access ->
                      access.getTarget().getName().equals("accessSession")
                          && access.getTarget().getOwner().isAssignableTo(StreamingService.class)))
          .because(
              "it counts as a request of the player and can find a later start (ADR 0129): use"
                  + " findSession(registration)");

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
              describe(
                  "makes a registration for an identifier",
                  access ->
                      access.getTarget().getOwner().isEquivalentTo(StreamSessionRegistration.class)
                          && takesAnIdentifierFirst(access.getTarget())))
          .because(
              "only a restart starts a known stream session again (ADR 0129): pass its"
                  + " registration on, or use forNewStreamSession() for a new one");

  @ParameterizedTest
  @ValueSource(
      classes = {
        EndsByIdentifier.class,
        FindsByReference.class,
        CountsAnAccess.class,
        FindsThroughTheStreamingImplementation.class,
        FindsThroughTheRegistryImplementation.class,
        EndsThroughANewMethod.class
      })
  @DisplayName("Should reject a look-up by identifier when it is outside the edges")
  void shouldRejectALookUpByIdentifierWhenItIsOutsideTheEdges(Class<?> outsideTheEdges) {
    assertThat(violations(onlyTheEdgesFindAStreamSessionByItsIdentifier, outsideTheEdges))
        .singleElement()
        .asString()
        .contains(outsideTheEdges.getName());
  }

  @Test
  @DisplayName("Should reject a player's request when no stream request makes it")
  void shouldRejectAPlayersRequestWhenNoStreamRequestMakesIt() {
    assertThat(violations(onlyAStreamRequestAsksAsThePlayer, AsksAsThePlayer.class))
        .singleElement()
        .asString()
        .contains(AsksAsThePlayer.class.getName());
  }

  @ParameterizedTest
  @ValueSource(classes = {InventsARegistration.class, BuildsARegistration.class})
  @DisplayName("Should reject a new registration of an identifier when no restart makes it")
  void shouldRejectANewRegistrationOfAnIdentifierWhenNoRestartMakesIt(Class<?> noRestart) {
    assertThat(violations(onlyARestartRegistersAnIdentifierAgain, noRestart))
        .singleElement()
        .asString()
        .contains(noRestart.getName());
  }

  private static boolean takesAnIdentifier(AccessTarget target) {
    var owner = target.getOwner();
    return takesAnIdentifierFirst(target)
        && (owner.isAssignableTo(RuntimeStreamSessionRegistry.class)
            || owner.isAssignableTo(StreamingService.class));
  }

  private static boolean takesAnIdentifierFirst(AccessTarget target) {
    return target instanceof CodeUnitAccessTarget codeUnit
        && codeUnit.getRawParameterTypes().stream()
            .findFirst()
            .filter(type -> type.isEquivalentTo(UUID.class))
            .isPresent();
  }

  private static List<String> violations(ArchRule rule, Class<?> sample) {
    var classes = new ClassFileImporter().importClasses(sample);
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

  private record CountsAnAccess(RuntimeStreamSessionRegistry registry) {
    StreamSessionAccess access(UUID streamSessionId) {
      return registry.access(streamSessionId, _ -> true, Instant.EPOCH);
    }
  }

  private record FindsThroughTheStreamingImplementation(HlsStreamingService streams) {
    Optional<?> find(UUID streamSessionId) {
      return streams.findSession(streamSessionId);
    }
  }

  private record FindsThroughTheRegistryImplementation(InMemoryStreamSessionRegistry registry) {
    Optional<?> find(UUID streamSessionId) {
      return registry.findById(streamSessionId);
    }
  }

  private interface EndingByIdentifier extends StreamingService {
    void destroySession(UUID streamSessionId);
  }

  private record EndsThroughANewMethod(EndingByIdentifier streams) {
    void end(UUID streamSessionId) {
      streams.destroySession(streamSessionId);
    }
  }

  private record AsksAsThePlayer(StreamingService streams) {
    StreamSessionAccess ask(PlaybackRequest request) {
      return streams.accessSession(request);
    }
  }

  private record InventsARegistration(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams.destroySession(StreamSessionRegistration.forStartOf(streamSessionId));
    }
  }

  private record BuildsARegistration(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams.destroySession(new StreamSessionRegistration(streamSessionId, UUID.randomUUID()));
    }
  }
}
