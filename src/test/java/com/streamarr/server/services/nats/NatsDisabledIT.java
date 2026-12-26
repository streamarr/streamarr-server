package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.graphql.subscriptions.LibraryEventBridge;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshotBridge;
import com.streamarr.server.services.streaming.activestream.PlaybackSessionEndBridge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

@Tag("IntegrationTest")
@DisplayName("NATS Disabled Integration Tests")
class NatsDisabledIT extends AbstractIntegrationTest {

  @Autowired private ApplicationContext context;

  @Test
  @DisplayName("Should create neither NATS messaging nor its bridge when no NATS URL is set")
  void shouldCreateNeitherNatsMessagingNorItsBridgeWhenNoNatsUrlIsSet() {
    assertThat(context.getEnvironment().containsProperty("nats.url")).isFalse();

    assertThat(context.getBeanNamesForType(NatsMessaging.class)).isEmpty();
    assertThat(context.getBeanNamesForType(LibraryEventBridge.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ActiveStreamSnapshotBridge.class)).isEmpty();
    assertThat(context.getBeanNamesForType(PlaybackSessionEndBridge.class)).isEmpty();
  }
}
