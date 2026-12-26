package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.server.properties.NatsProperties;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

@Tag("UnitTest")
@DisplayName("NATS Messaging Tests")
class NatsMessagingTest {

  @Test
  @DisplayName("Should not fail the publisher when it publishes before NATS messaging starts")
  void shouldNotFailThePublisherWhenItPublishesBeforeNatsMessagingStarts() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));
    var event =
        LibraryEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setLibraryAdded(LibraryAdded.newBuilder().setLibraryId(UUID.randomUUID().toString()))
            .build();

    assertThatCode(() -> messaging.publish(NatsSubject.LIBRARY_EVENTS, event))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName(
      "Should report the message as not handed to NATS when NATS messaging has not started")
  void shouldReportTheMessageAsNotHandedToNatsWhenNatsMessagingHasNotStarted() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));
    var event =
        LibraryEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setLibraryAdded(LibraryAdded.newBuilder().setLibraryId(UUID.randomUUID().toString()))
            .build();

    assertThat(messaging.publish(NatsSubject.LIBRARY_EVENTS, event)).isFalse();
  }

  @Test
  @DisplayName("Should not count as connected when NATS messaging has not started")
  void shouldNotCountAsConnectedWhenNatsMessagingHasNotStarted() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));

    assertThat(messaging.isConnected()).isFalse();
  }

  @Test
  @DisplayName("Should not fail the caller when a listen closes before NATS messaging connects")
  void shouldNotFailTheCallerWhenAListenClosesBeforeNatsMessagingConnects() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));
    var listen = messaging.listen(NatsSubject.playback(UUID.randomUUID()), _ -> {});

    assertThatCode(listen::close).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("Should keep reconnecting without a limit when NATS stays unreachable")
  void shouldKeepReconnectingWithoutALimitWhenNatsStaysUnreachable() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));

    var options = messaging.connectionOptions((_, _) -> {});

    assertThat(options.getMaxReconnect()).isEqualTo(-1);
  }

  @Test
  @DisplayName("Should drop a publish instead of waiting when the client's outgoing queue is full")
  void shouldDropAPublishInsteadOfWaitingWhenTheClientsOutgoingQueueIsFull() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));

    var options = messaging.connectionOptions((_, _) -> {});

    assertThat(options.isDiscardMessagesWhenOutgoingQueueFull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should start before the web server takes requests and stop after the web server stops"
          + " when Spring orders the lifecycles")
  void
      shouldStartBeforeTheWebServerTakesRequestsAndStopAfterTheWebServerStopsWhenSpringOrdersTheLifecycles() {
    var messaging = new NatsMessaging(new NatsProperties("nats://localhost:4222"));

    assertThat(messaging.getPhase())
        .as("Spring starts lower phases first and stops them last")
        .isLessThan(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE);
  }
}
