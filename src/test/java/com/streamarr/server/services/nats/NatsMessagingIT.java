package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.google.protobuf.ByteString;
import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.librarywatcher.v1.LibraryFolder;
import com.streamarr.librarywatcher.v1.LibraryListReply;
import com.streamarr.librarywatcher.v1.LibraryListRequest;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.properties.NatsProperties;
import io.nats.client.Connection;
import io.nats.client.Options;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("NATS Messaging Integration Tests")
class NatsMessagingIT {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final String LIBRARY_EVENTS = "streamarr.library.events";
  private static final String LIBRARY_LIST = "streamarr.library.list";

  @Test
  @DisplayName("Should receive messages when its first connection to NATS fails")
  void shouldReceiveMessagesWhenItsFirstConnectionToNatsFails() throws InterruptedException {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      try (var otherProcess = nats.server().connect()) {
        nats.resetEachConnection();
        messaging.start();
        await().atMost(BOUND).until(() -> nats.server().clientConnections().everOpened() >= 2);

        nats.release();

        awaitReceiving(otherProcess, received);
      } finally {
        messaging.stop();
      }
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
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      try (var otherProcess = nats.server().connect()) {
        nats.holdServerReplies();
        messaging.start();
        awaitOpenConnections(nats, 2);
        messaging.stop();
        messaging.start();
        awaitOpenConnections(nats, 3);
        nats.release();
        awaitReceiving(otherProcess, received);
        var event = libraryAdded();
        var next = libraryAdded();
        otherProcess.publish(LIBRARY_EVENTS, event.toByteArray());
        otherProcess.publish(LIBRARY_EVENTS, next.toByteArray());
        assertThat(take(received)).isEqualTo(event);
        assertThat(take(received)).isEqualTo(next);
        assertThat(nats.server().clientConnections().everOpened()).isEqualTo(3);

        messaging.stop();

        await()
            .atMost(BOUND)
            .untilAsserted(() -> assertThat(nats.server().clientConnections().open()).isEqualTo(1));
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName("Should receive each message once when NATS restores the same connection")
  void shouldReceiveEachMessageOnceWhenNatsRestoresTheSameConnection() throws InterruptedException {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      messaging.start();
      try (var otherProcess = nats.server().connect()) {
        awaitReceiving(otherProcess, received);
        nats.cut();
        await().atMost(BOUND).until(() -> nats.server().clientConnections().open() == 1);
        nats.restore();
        awaitReceiving(otherProcess, received);
        var first = libraryAdded();
        var second = libraryAdded();

        otherProcess.publish(LIBRARY_EVENTS, first.toByteArray());
        otherProcess.publish(LIBRARY_EVENTS, second.toByteArray());

        assertThat(take(received)).isEqualTo(first);
        assertThat(take(received)).isEqualTo(second);
        assertThat(nats.server().clientSubscriptions()).isEqualTo(1);
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName("Should run no reconnect action when the first connection to NATS succeeds")
  void shouldRunNoReconnectActionWhenTheFirstConnectionToNatsSucceeds()
      throws InterruptedException {
    var nats = NatsServerContainer.shared();
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    var received = receiving(messaging);
    var reconnects = reconnects(messaging);
    messaging.start();
    try (var otherProcess = nats.connect()) {
      awaitReceiving(otherProcess, received);

      assertThat(reconnects).isEmpty();
    } finally {
      messaging.stop();
    }
  }

  @Test
  @DisplayName("Should run each reconnect action when the NATS server restarts")
  void shouldRunEachReconnectActionWhenTheNatsServerRestarts() throws InterruptedException {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      var first = reconnects(messaging);
      var second = reconnects(messaging);
      messaging.start();
      try (var otherProcess = nats.connect()) {
        awaitReceiving(otherProcess, received);

        nats.restartServer();

        assertThat(first.poll(CONNECT_BOUND.toMillis(), TimeUnit.MILLISECONDS)).isNotNull();
        assertThat(second.poll(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isNotNull();
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName(
      "Should run the reconnect action when the first connection to NATS follows a failed one")
  void shouldRunTheReconnectActionWhenTheFirstConnectionToNatsFollowsAFailedOne()
      throws InterruptedException {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var reconnects = reconnects(messaging);
      nats.resetEachConnection();
      messaging.start();
      try {
        await().atMost(BOUND).until(() -> nats.server().clientConnections().everOpened() >= 2);

        nats.release();

        assertThat(reconnects.poll(CONNECT_BOUND.toMillis(), TimeUnit.MILLISECONDS)).isNotNull();
      } finally {
        messaging.stop();
      }
    }
  }

  @Test
  @DisplayName(
      "Should receive messages when a reconnect action runs after a failed first connection")
  void shouldReceiveMessagesWhenAReconnectActionRunsAfterAFailedFirstConnection()
      throws InterruptedException {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var received = receiving(messaging);
      var receivingDuringAction = new LinkedBlockingQueue<Boolean>();
      try (var otherProcess = nats.server().connect()) {
        var probe = libraryAdded().toByteArray();
        messaging.whenReconnected(
            () -> {
              NatsTraffic.publishUntil(
                  otherProcess, LIBRARY_EVENTS, probe, () -> !received.isEmpty());
              receivingDuringAction.add(true);
            });
        nats.resetEachConnection();
        messaging.start();
        await().atMost(BOUND).until(() -> nats.server().clientConnections().everOpened() >= 3);

        nats.release();

        assertThat(receivingDuringAction.poll(CONNECT_BOUND.toMillis(), TimeUnit.MILLISECONDS))
            .isNotNull();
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

  @Test
  @DisplayName("Should drop a message and keep publishing when NATS refuses the message's size")
  void shouldDropAMessageAndKeepPublishingWhenNatsRefusesTheMessagesSize()
      throws InterruptedException {
    var nats = NatsServerContainer.shared();
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    var received = receiving(messaging);
    messaging.start();
    try (var otherProcess = nats.connect()) {
      awaitReceiving(otherProcess, received);
      var oversized =
          libraryAdded().toBuilder()
              .setServerInstanceId("x".repeat((int) otherProcess.getMaxPayload()))
              .build();
      var next = libraryAdded();

      assertThatCode(() -> messaging.publish(NatsSubject.LIBRARY_EVENTS, oversized))
          .doesNotThrowAnyException();
      messaging.publish(NatsSubject.LIBRARY_EVENTS, next);

      assertThat(take(received)).isEqualTo(next);
    } finally {
      messaging.stop();
    }
  }

  @Test
  @DisplayName("Should answer each request once when two server instances answer the subject")
  void shouldAnswerEachRequestOnceWhenTwoServerInstancesAnswerTheSubject() throws Exception {
    try (var nats = NatsServerContainer.dedicated()) {
      nats.start();
      var answers = new AtomicInteger();
      var reply =
          LibraryListReply.newBuilder()
              .addLibraries(
                  LibraryFolder.newBuilder()
                      .setLibraryId(UUID.randomUUID().toString())
                      .setFolder(ByteString.copyFromUtf8("/media/movies")))
              .build();
      var first = answering(nats, answers, reply);
      var second = answering(nats, answers, reply);
      try (var otherProcess = nats.connect()) {
        await().atMost(CONNECT_BOUND).until(() -> nats.clientSubscriptions() >= 2);

        for (var request = 0; request < 10; request++) {
          assertThat(requestLibraryList(otherProcess)).isEqualTo(reply);
        }

        assertThat(answers).hasValue(10);
      } finally {
        first.stop();
        second.stop();
      }
    }
  }

  private static NatsMessaging answering(
      NatsServerContainer nats, AtomicInteger answers, LibraryListReply reply) {
    var messaging = new NatsMessaging(new NatsProperties(nats.url()));
    messaging.respond(
        NatsSubject.LIBRARY_LIST,
        _ -> {
          answers.incrementAndGet();
          return reply;
        });
    messaging.start();
    return messaging;
  }

  private static LibraryListReply requestLibraryList(Connection otherProcess) throws Exception {
    var answer =
        otherProcess
            .request(LIBRARY_LIST, LibraryListRequest.getDefaultInstance().toByteArray())
            .get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
    return LibraryListReply.parseFrom(answer.getData());
  }

  // The held handshakes must reach the server before the client's two-second connect timeout.
  private static void awaitOpenConnections(ProxiedNatsServer nats, int open) {
    await()
        .atMost(BOUND)
        .pollInterval(Duration.ofMillis(10))
        .until(() -> nats.server().clientConnections().open() == open);
  }

  private static BlockingQueue<LibraryEvent> receiving(NatsMessaging messaging) {
    var received = new LinkedBlockingQueue<LibraryEvent>();
    messaging.subscribe(NatsSubject.LIBRARY_EVENTS, received::add);
    return received;
  }

  private static BlockingQueue<Boolean> reconnects(NatsMessaging messaging) {
    var reconnects = new LinkedBlockingQueue<Boolean>();
    messaging.whenReconnected(() -> reconnects.add(true));
    return reconnects;
  }

  // The client connects and subscribes on threads of its own, so the test publishes until a
  // message arrives. One connection's messages arrive in order, so the fence is the last probe.
  private static void awaitReceiving(Connection otherProcess, BlockingQueue<LibraryEvent> received)
      throws InterruptedException {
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
    var deadline = System.nanoTime() + BOUND.toNanos();
    for (var event = received.poll(BOUND.toNanos(), TimeUnit.NANOSECONDS);
        !fence.equals(event);
        event = received.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
      assertThat(event).as("the fence within %s", BOUND).isNotNull();
    }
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
}
