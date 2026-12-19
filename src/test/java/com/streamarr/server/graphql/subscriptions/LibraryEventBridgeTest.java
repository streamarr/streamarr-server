package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@DisplayName("Library Event Bridge Tests")
class LibraryEventBridgeTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final SubscriptionProperties properties =
      new SubscriptionProperties(64, 32, DataSize.ofMegabytes(1), Duration.ofSeconds(10));

  @Test
  @DisplayName(
      "Should refuse to build when its library contents listener or its removed media file"
          + " sessions are missing")
  void shouldRefuseToBuildWhenItsLibraryContentsListenerOrItsRemovedMediaFileSessionsAreMissing() {
    var withoutLibraryContents =
        bridgeWithItsLibrariesListener()
            .sessions(removedMediaFileSessionsBuilder(new FakeStreamingService()).build());
    var withoutSessions =
        bridgeWithItsLibrariesListener()
            .libraryContents(
                new LibraryContentsEventListener(
                    new LibraryContentsBroadcasters(
                        meterRegistry, Schedulers.immediate(), properties)));

    assertThatThrownBy(withoutLibraryContents::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("libraryContents");
    assertThatThrownBy(withoutSessions::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("sessions");
  }

  private LibraryEventBridge.LibraryEventBridgeBuilder bridgeWithItsLibrariesListener() {
    return LibraryEventBridge.builder()
        .nats(new NatsMessaging(new NatsProperties("nats://localhost:4222")))
        .serverInstance(new ServerInstance())
        .libraries(
            new LibraryEventListener(
                LibraryQueryService.builder().libraries(new FakeLibraryRepository()).build(),
                new LibraryBroadcasters(meterRegistry, Schedulers.immediate(), properties),
                meterRegistry));
  }
}
