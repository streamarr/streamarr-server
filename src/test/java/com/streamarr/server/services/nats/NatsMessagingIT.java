package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.properties.NatsProperties;
import io.nats.client.Connection;
import io.nats.client.Options;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("NATS Messaging Integration Tests")
class NatsMessagingIT {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final String LIBRARY_EVENTS = "streamarr.library.events";

  @Test
  @DisplayName("Should receive messages when NATS starts after the server instance")
  void shouldReceiveMessagesWhenNatsStartsAfterTheServerInstance() throws InterruptedException {
    var port = unusedPort();
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:" + port));
    var received = receiving(messaging);
    messaging.start();

    try (var nats = NatsServerContainer.onHostPort(port)) {
      nats.start();
      try (var otherProcess = nats.connect()) {
        awaitReceiving(otherProcess, received);
      }
    } finally {
      messaging.stop();
    }
  }

  @Test
  @DisplayName(
      "Should skip a message and keep receiving when a message is not of its subject's type")
  void shouldSkipAMessageAndKeepReceivingWhenAMessageIsNotOfItsSubjectsType()
      throws InterruptedException {
    var nats = NatsServerContainer.shared();
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    var received = receiving(messaging);
    messaging.start();
    try (var otherProcess = nats.connect()) {
      awaitReceiving(otherProcess, received);
      var valid = libraryAdded();
      // A length-delimited field that claims five bytes but carries one.
      var truncated = new byte[] {0x12, 0x05, 0x01};

      otherProcess.publish(LIBRARY_EVENTS, truncated);
      otherProcess.publish(LIBRARY_EVENTS, valid.toByteArray());

      assertThat(take(received)).isEqualTo(valid);
    } finally {
      messaging.stop();
    }
  }

  @Test
  @DisplayName("Should receive messages when a subscription is added after NATS connects")
  void shouldReceiveMessagesWhenASubscriptionIsAddedAfterNatsConnects()
      throws InterruptedException {
    var nats = NatsServerContainer.shared();
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    var first = receiving(messaging);
    messaging.start();
    try (var otherProcess = nats.connect()) {
      awaitReceiving(otherProcess, first);
      var later = receiving(messaging);
      awaitReceiving(otherProcess, later);
      var event = libraryAdded();

      otherProcess.publish(LIBRARY_EVENTS, event.toByteArray());

      assertThat(take(later)).isEqualTo(event);
    } finally {
      messaging.stop();
    }
  }

  @Test
  @DisplayName("Should receive messages when NATS messaging starts again after it stops")
  void shouldReceiveMessagesWhenNatsMessagingStartsAgainAfterItStops() throws InterruptedException {
    var nats = NatsServerContainer.shared();
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    var received = receiving(messaging);
    try (var otherProcess = nats.connect()) {
      messaging.start();
      awaitReceiving(otherProcess, received);
      messaging.stop();
      messaging.start();
      awaitReceiving(otherProcess, received);
      var event = libraryAdded();

      otherProcess.publish(LIBRARY_EVENTS, event.toByteArray());

      assertThat(take(received)).isEqualTo(event);
    } finally {
      messaging.stop();
    }
  }

  @Test
  @DisplayName("Should leave no connection open when it stops after restarting before connecting")
  void shouldLeaveNoConnectionOpenWhenItStopsAfterRestartingBeforeConnecting()
      throws InterruptedException {
    try (var nats = NatsServerContainer.dedicated()) {
      nats.start();
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      try (var otherProcess = nats.connect()) {
        messaging.start();
        messaging.stop();
        messaging.start();
        awaitReceiving(otherProcess, received);
        // The first start's connection reaches the server too; this one counts no other test's.
        await().atMost(BOUND).until(() -> nats.clientConnections().everOpened() == 3);

        messaging.stop();

        await()
            .atMost(BOUND)
            .untilAsserted(() -> assertThat(nats.clientConnections().open()).isEqualTo(1));
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName("Should leave no connection open when it stops after starting twice")
  void shouldLeaveNoConnectionOpenWhenItStopsAfterStartingTwice() throws InterruptedException {
    try (var nats = NatsServerContainer.dedicated()) {
      nats.start();
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      try (var otherProcess = nats.connect()) {
        messaging.start();
        awaitReceiving(otherProcess, received);
        messaging.start();

        messaging.stop();

        await()
            .atMost(BOUND)
            .untilAsserted(() -> assertThat(nats.clientConnections().open()).isEqualTo(1));
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName(
      "Should return from each publish when NATS is unreachable and the outgoing queue is full")
  void shouldReturnFromEachPublishWhenNatsIsUnreachableAndTheOutgoingQueueIsFull()
      throws InterruptedException {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      messaging.start();
      try (var otherProcess = nats.server().connect()) {
        awaitReceiving(otherProcess, received);
        nats.cut();
        await().atMost(BOUND).until(() -> nats.server().clientConnections().open() == 1);

        assertTimeoutPreemptively(
            BOUND,
            () -> {
              for (var i = 0; i < 2 * Options.DEFAULT_MAX_MESSAGES_IN_OUTGOING_QUEUE; i++) {
                messaging.publish(NatsSubject.LIBRARY_EVENTS, libraryAdded());
              }
            });
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName("Should not fail the publisher when the NATS connection has closed")
  void shouldNotFailThePublisherWhenTheNatsConnectionHasClosed() throws InterruptedException {
    var nats = NatsServerContainer.shared();
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    var received = receiving(messaging);
    messaging.start();
    try (var otherProcess = nats.connect()) {
      awaitReceiving(otherProcess, received);
    }

    messaging.stop();

    assertThatCode(() -> messaging.publish(NatsSubject.LIBRARY_EVENTS, libraryAdded()))
        .doesNotThrowAnyException();
  }

  private static BlockingQueue<LibraryEvent> receiving(NatsMessaging messaging) {
    var received = new LinkedBlockingQueue<LibraryEvent>();
    messaging.subscribe(NatsSubject.LIBRARY_EVENTS, received::add);
    return received;
  }

  // The client connects and subscribes on threads of its own, so the test publishes until a
  // message arrives. One connection's messages arrive in order, so the fence is the last probe.
  private static void awaitReceiving(
      Connection otherProcess, BlockingQueue<LibraryEvent> received) {
    var probe = libraryAdded().toByteArray();
    await()
        .atMost(CONNECT_BOUND)
        .until(
            () -> {
              otherProcess.publish(LIBRARY_EVENTS, probe);
              return !received.isEmpty();
            });
    var fence = libraryAdded();
    otherProcess.publish(LIBRARY_EVENTS, fence.toByteArray());
    await().atMost(BOUND).until(() -> takeThrough(received, fence));
  }

  private static boolean takeThrough(BlockingQueue<LibraryEvent> received, LibraryEvent fence) {
    for (var event = received.poll(); event != null; event = received.poll()) {
      if (event.equals(fence)) {
        return true;
      }
    }

    return false;
  }

  private static LibraryEvent take(BlockingQueue<LibraryEvent> received) {
    try {
      var event = received.poll(BOUND.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(event).as("a message within %s", BOUND).isNotNull();
      return event;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for a message", e);
    }
  }

  private static LibraryEvent libraryAdded() {
    return LibraryEvent.newBuilder()
        .setServerInstanceId(UUID.randomUUID().toString())
        .setLibraryAdded(LibraryAdded.newBuilder().setLibraryId(UUID.randomUUID().toString()))
        .build();
  }

  private static int unusedPort() {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
