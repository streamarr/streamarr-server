package com.streamarr.server.graphql.subscriptions;

import static org.awaitility.Awaitility.await;

import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryItemCountChanged;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Duration;
import java.util.UUID;
import lombok.Getter;
import org.springframework.util.unit.DataSize;
import reactor.core.scheduler.Schedulers;

/**
 * The library subscriptions of a server instance beside the one under test, built from the
 * production classes and connected to the same NATS server and library data.
 */
@Getter
final class LibrarySubscriptionsInstance implements AutoCloseable {

  static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final int OPERATION_BUFFER = 64;
  private static final int MAX_OPERATIONS_PER_CONNECTION = 32;
  private static final DataSize CONNECTION_SEND_BUFFER = DataSize.ofMegabytes(1);
  private static final Duration DELIVERY_FETCH_TIMEOUT = Duration.ofSeconds(10);

  private final NatsMessaging nats;
  private final LibraryBroadcasters broadcasters;
  private final LibraryContentsBroadcasters contentsBroadcasters;
  private final LibraryEventBridge bridge;

  LibrarySubscriptionsInstance(String natsUrl, LibraryQueryService libraryQueries) {
    var meterRegistry = new SimpleMeterRegistry();
    var properties =
        new SubscriptionProperties(
            OPERATION_BUFFER,
            MAX_OPERATIONS_PER_CONNECTION,
            CONNECTION_SEND_BUFFER,
            DELIVERY_FETCH_TIMEOUT);
    broadcasters = new LibraryBroadcasters(meterRegistry, Schedulers.immediate(), properties);
    contentsBroadcasters =
        new LibraryContentsBroadcasters(meterRegistry, Schedulers.immediate(), properties);
    nats = new NatsMessaging(new NatsProperties(natsUrl));
    bridge =
        LibraryEventBridge.builder()
            .nats(nats)
            .serverInstance(new ServerInstance())
            .libraries(new LibraryEventListener(libraryQueries, broadcasters, meterRegistry))
            .libraryContents(new LibraryContentsEventListener(contentsBroadcasters))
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
    receiving.getCounts().register(probedLibrary).subscribe(counts);
    var probe =
        LibraryEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setLibraryItemCountChanged(
                LibraryItemCountChanged.newBuilder().setLibraryId(probedLibrary.toString()))
            .build()
            .toByteArray();

    await()
        .atMost(CONNECT_BOUND)
        .until(
            () -> {
              publisher.publish("streamarr.library.events", probe);
              return counts.hasValues();
            });
    counts.dispose();
  }

  @Override
  public void close() {
    nats.stop();
  }
}
