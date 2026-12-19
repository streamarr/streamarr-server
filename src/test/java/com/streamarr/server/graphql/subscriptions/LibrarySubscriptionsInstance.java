package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.RemovedMediaFileSessionsFixture.removedMediaFileSessionsBuilder;
import static org.awaitility.Awaitility.await;

import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryItemCountChanged;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.library.ScanStopListener;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import reactor.core.scheduler.Schedulers;

/**
 * The library subscriptions of a server instance beside the one under test, built from the
 * production classes and connected to the same NATS server and library data.
 */
@Getter
final class LibrarySubscriptionsInstance implements AutoCloseable {

  static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final Map<String, String> SUBSCRIPTION_SETTINGS =
      Map.of(
          "graphql.subscriptions.operation-buffer", "64",
          "graphql.subscriptions.max-operations-per-connection", "32",
          "graphql.subscriptions.connection-send-buffer", "1MB",
          "graphql.subscriptions.delivery-fetch-timeout", "10s");

  private final NatsMessaging nats;
  private final LibraryBroadcasters broadcasters;
  private final LibraryContentsBroadcasters contentsBroadcasters;
  private final LibraryEventBridge bridge;
  private final ProbeAttemptEnds attemptEnds;

  LibrarySubscriptionsInstance(String natsUrl, LibraryQueryService libraryQueries) {
    var meterRegistry = new SimpleMeterRegistry();
    var properties =
        new Binder(new MapConfigurationPropertySource(SUBSCRIPTION_SETTINGS))
            .bindOrCreate("graphql.subscriptions", SubscriptionProperties.class);
    broadcasters = new LibraryBroadcasters(meterRegistry, Schedulers.immediate(), properties);
    contentsBroadcasters =
        new LibraryContentsBroadcasters(meterRegistry, Schedulers.immediate(), properties);
    nats = new NatsMessaging(new NatsProperties(natsUrl));
    attemptEnds = new ProbeAttemptEnds(meterRegistry);
    bridge =
        LibraryEventBridge.builder()
            .nats(nats)
            .serverInstance(new ServerInstance())
            .libraries(new LibraryEventListener(libraryQueries, broadcasters, meterRegistry))
            .libraryContents(new LibraryContentsEventListener(contentsBroadcasters))
            .sessions(removedMediaFileSessionsBuilder(new FakeStreamingService()).build())
            .scanStops(new ScanStopListener(attemptEnds))
            .build();
    nats.start();
  }

  /**
   * Waits until another process's library events reach the instance. The client connects and
   * subscribes on threads of its own, so the test publishes until a message arrives.
   */
  static void awaitReceivingFrom(Connection publisher, LibraryContentsBroadcasters receiving) {
    var probedLibrary = UUID.randomUUID();
    var counts = new RecordingSubscriber<UUID>(Long.MAX_VALUE);
    receiving.getItemCountChanges().register(probedLibrary).subscribe(counts);
    var probe =
        LibraryEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setLibraryItemCountChanged(
                LibraryItemCountChanged.newBuilder().setLibraryId(probedLibrary.toString()))
            .build()
            .toByteArray();

    try {
      await()
          .atMost(CONNECT_BOUND)
          .until(() -> {
            publisher.publish("streamarr.library.events", probe);
            return counts.hasValues();
          });
    } finally {
      counts.dispose();
    }
  }

  @Override
  public void close() {
    nats.stop();
  }
}
