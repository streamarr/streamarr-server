package com.streamarr.server;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.controllers.StreamController;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.signed.StreamSessionRestarts;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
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

  // The only calls that may name an identifier. A client names it in a stream URL or in a timeline
  // report. StreamSessionService answers the calls for a stream URL. The two look-ups of a
  // registration start from its identifier, and a restart gives a known one a new registration.
  private static final Set<Call> EDGES =
      Set.of(
          new Call(StreamController.class, "accessStreamSession", "accessSession"),
          new Call(StreamSessionService.class, "accessSession", "access"),
          new Call(StreamSessionRestarts.class, "holds", "findSession"),
          new Call(StreamSessionService.class, "findSession", "findById"),
          new Call(SessionProgressService.class, "reportStreamSessionTimeline", "findById"),
          new Call(SessionProgressService.class, "playbackSessionOf", "findById"),
          new Call(StreamingService.class, "findSession", "findSession"),
          new Call(InMemoryStreamSessionRegistry.class, "find", "findById"),
          new Call(
              StreamSessionRestarts.class.getPackageName() + ".StreamSessionReplay",
              "of",
              "forStartOf"));

  @ArchTest
  static final ArchRule onlyTheEdgesFindAStreamSessionByItsIdentifier =
      onlyTheseFindAStreamSessionByItsIdentifier(EDGES);

  @ArchTest
  static final ArchRule onlyAStreamRequestAsksAsThePlayer =
      noClasses()
          .should()
          .accessTargetWhere(
              describe(
                  "asks for a stream session as its player",
                  access ->
                      takes(PlaybackRequest.class, access.getTarget())
                          && holdsStreamSessions(access.getTargetOwner())
                          && !EDGES.contains(Call.of(access))))
          .because(
              "it counts as a request of the player and can find a later start (ADR 0129): use"
                  + " findSession(registration)");

  @ArchTest
  static final ArchRule onlyARestartRegistersAnIdentifierAgain =
      noClasses()
          .that()
          .doNotBelongToAnyOf(StreamSessionRegistration.class)
          .should()
          .accessTargetWhere(
              describe(
                  "makes a registration for an identifier",
                  access ->
                      takes(UUID.class, access.getTarget())
                          && access.getTargetOwner().isEquivalentTo(StreamSessionRegistration.class)
                          && !EDGES.contains(Call.of(access))))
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
        EndsThroughANewMethod.class,
        FindsForAProfile.class,
        FindsThroughAPort.class
      })
  @DisplayName("Should reject a look-up by identifier when it is outside the edges")
  void shouldRejectALookUpByIdentifierWhenItIsOutsideTheEdges(Class<?> outsideTheEdges) {
    assertThat(violations(onlyTheEdgesFindAStreamSessionByItsIdentifier, outsideTheEdges))
        .singleElement()
        .asString()
        .contains(outsideTheEdges.getName());
  }

  @Test
  @DisplayName(
      "Should reject every other call of an edge when one of its calls may name an identifier")
  void shouldRejectEveryOtherCallOfAnEdgeWhenOneOfItsCallsMayNameAnIdentifier() {
    var rule =
        onlyTheseFindAStreamSessionByItsIdentifier(
            Set.of(new Call(Edge.class, "report", "findById")));

    assertThat(violations(rule, Edge.class))
        .satisfiesExactlyInAnyOrder(
            violation -> assertThat(violation).contains("Edge.report(", "Registry.access("),
            violation -> assertThat(violation).contains("Edge.end(", "Registry.findById("));
  }

  @ParameterizedTest
  @ValueSource(classes = {AsksAsThePlayer.class, AsksThroughANewMethod.class})
  @DisplayName("Should reject a player's request when no stream request makes it")
  void shouldRejectAPlayersRequestWhenNoStreamRequestMakesIt(Class<?> noStreamRequest) {
    assertThat(violations(onlyAStreamRequestAsksAsThePlayer, noStreamRequest))
        .singleElement()
        .asString()
        .contains(noStreamRequest.getName());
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

  private static ArchRule onlyTheseFindAStreamSessionByItsIdentifier(Set<Call> edges) {
    return noClasses()
        .should()
        .accessTargetWhere(
            describe(
                "finds a stream session by its identifier",
                access ->
                    takes(UUID.class, access.getTarget())
                        && holdsStreamSessions(access.getTargetOwner())
                        && !edges.contains(Call.of(access))))
        .because(
            "a later start has the same identifier (ADR 0129): keep the registration and use"
                + " find(registration) or findSession(registration)");
  }

  // A private method is no look-up: the calls that it makes are checked themselves.
  private static boolean takes(Class<?> parameter, AccessTarget target) {
    return target instanceof CodeUnitAccessTarget codeUnit
        && codeUnit.getRawParameterTypes().stream().anyMatch(type -> type.isEquivalentTo(parameter))
        && codeUnit
            .resolveMember()
            .filter(member -> member.getModifiers().contains(JavaModifier.PRIVATE))
            .isEmpty();
  }

  // Also a port that the registry or the streaming service implements beside its own interface.
  private static boolean holdsStreamSessions(JavaClass owner) {
    return Stream.concat(Stream.of(owner), owner.getAllSubclasses().stream())
        .anyMatch(type ->
            type.isAssignableTo(RuntimeStreamSessionRegistry.class)
                || type.isAssignableTo(StreamingService.class));
  }

  private static List<String> violations(ArchRule rule, Class<?> sample) {
    var classes = new ClassFileImporter().importClasses(sample);
    return rule.evaluate(classes).getFailureReport().getDetails();
  }

  private record Call(String caller, String method, String target) {
    Call(Class<?> caller, String method, String target) {
      this(caller.getName(), method, target);
    }

    static Call of(JavaAccess<?> access) {
      return new Call(
          access.getOriginOwner().getName(),
          access.getOrigin().getName(),
          access.getTarget().getName());
    }
  }

  private record EndsByIdentifier(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams
          .findSession(streamSessionId)
          .ifPresent(session -> streams.endStreamSession(session.getRegistration()));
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

  private record FindsThroughTheStreamingImplementation(StreamSessionService streams) {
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
    void endStreamSession(UUID streamSessionId);
  }

  private record EndsThroughANewMethod(EndingByIdentifier streams) {
    void end(UUID streamSessionId) {
      streams.endStreamSession(streamSessionId);
    }
  }

  private interface FindingForAProfile extends StreamingService {
    Optional<?> findSession(AuthenticatedIdentity identity, UUID streamSessionId);
  }

  private record FindsForAProfile(FindingForAProfile streams) {
    Optional<?> find(AuthenticatedIdentity identity, UUID streamSessionId) {
      return streams.findSession(identity, streamSessionId);
    }
  }

  private interface HeldStreams {
    boolean holds(UUID streamSessionId);
  }

  private interface StreamsBehindAPort extends StreamingService, HeldStreams {}

  private record FindsThroughAPort(StreamsBehindAPort streams) {
    boolean holds(UUID streamSessionId) {
      HeldStreams port = streams;
      return port.holds(streamSessionId);
    }
  }

  private record Edge(RuntimeStreamSessionRegistry registry) {
    Optional<?> report(UUID streamSessionId) {
      registry.access(streamSessionId, _ -> true, Instant.EPOCH);
      return registry.findById(streamSessionId);
    }

    Optional<?> end(UUID streamSessionId) {
      return registry.findById(streamSessionId);
    }
  }

  private record AsksAsThePlayer(StreamingService streams) {
    StreamSessionAccess ask(PlaybackRequest request) {
      return streams.accessSession(request);
    }
  }

  private interface AskingForThePlayer extends StreamingService {
    StreamSessionAccess findForPlayer(PlaybackRequest request);
  }

  private record AsksThroughANewMethod(AskingForThePlayer streams) {
    StreamSessionAccess ask(PlaybackRequest request) {
      return streams.findForPlayer(request);
    }
  }

  private record InventsARegistration(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams.endStreamSession(StreamSessionRegistration.forStartOf(streamSessionId));
    }
  }

  private record BuildsARegistration(StreamingService streams) {
    void end(UUID streamSessionId) {
      streams.endStreamSession(new StreamSessionRegistration(streamSessionId, UUID.randomUUID()));
    }
  }
}
