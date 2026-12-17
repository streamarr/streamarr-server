package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.server.properties.NatsProperties;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
}
