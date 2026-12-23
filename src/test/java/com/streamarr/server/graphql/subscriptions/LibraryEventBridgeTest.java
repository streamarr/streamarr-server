package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.RemovedMediaFileSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.util.unit.DataSize;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@DisplayName("Library Event Bridge Tests")
class LibraryEventBridgeTest {

  private static final SimpleMeterRegistry METER_REGISTRY = new SimpleMeterRegistry();
  private static final SubscriptionProperties PROPERTIES =
      new SubscriptionProperties(64, 32, DataSize.ofMegabytes(1), Duration.ofSeconds(10));

  @ParameterizedTest(name = "{0}")
  @MethodSource("bridgesWithoutACollaborator")
  @DisplayName("Should refuse to build the bridge and name the collaborator when one is missing")
  void shouldRefuseToBuildTheBridgeAndNameTheCollaboratorWhenOneIsMissing(
      LibraryEventBridge.LibraryEventBridgeBuilder bridge, String parameter) {
    assertThatNullPointerException()
        .isThrownBy(bridge::build)
        .withMessage(parameter + " is marked non-null but is null");
  }

  static Stream<Arguments> bridgesWithoutACollaborator() {
    return Stream.of(
        arguments(
            named(
                "no NATS messaging",
                LibraryEventBridge.builder()
                    .serverInstance(new ServerInstance())
                    .libraries(librariesListener())
                    .libraryContents(libraryContentsListener())
                    .sessions(sessions())),
            "nats"),
        arguments(
            named(
                "no server instance",
                LibraryEventBridge.builder()
                    .nats(nats())
                    .libraries(librariesListener())
                    .libraryContents(libraryContentsListener())
                    .sessions(sessions())),
            "serverInstance"),
        arguments(
            named(
                "no libraries listener",
                LibraryEventBridge.builder()
                    .nats(nats())
                    .serverInstance(new ServerInstance())
                    .libraryContents(libraryContentsListener())
                    .sessions(sessions())),
            "libraries"),
        arguments(
            named(
                "no library contents listener",
                LibraryEventBridge.builder()
                    .nats(nats())
                    .serverInstance(new ServerInstance())
                    .libraries(librariesListener())
                    .sessions(sessions())),
            "libraryContents"),
        arguments(
            named(
                "no removed media file sessions",
                LibraryEventBridge.builder()
                    .nats(nats())
                    .serverInstance(new ServerInstance())
                    .libraries(librariesListener())
                    .libraryContents(libraryContentsListener())),
            "sessions"));
  }

  private static NatsMessaging nats() {
    return new NatsMessaging(new NatsProperties("nats://localhost:4222"));
  }

  private static LibraryEventListener librariesListener() {
    return new LibraryEventListener(
        LibraryQueryService.builder().libraries(new FakeLibraryRepository()).build(),
        new LibraryBroadcasters(METER_REGISTRY, Schedulers.immediate(), PROPERTIES),
        METER_REGISTRY);
  }

  private static LibraryContentsEventListener libraryContentsListener() {
    return new LibraryContentsEventListener(
        new LibraryContentsBroadcasters(METER_REGISTRY, Schedulers.immediate(), PROPERTIES));
  }

  private static RemovedMediaFileSessions sessions() {
    return removedMediaFileSessionsBuilder(new FakeStreamingService()).build();
  }
}
