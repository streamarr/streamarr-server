package com.streamarr.server.services.artwork;

import com.streamarr.artwork.v1.ArtworkEvent;
import com.streamarr.artwork.v1.ArtworkResultsStored;
import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Publishes each target whose primary artwork results committed here to the other server instances
 * through NATS, and signals the targets they publish to this instance's waits for primary artwork.
 * A waiting library operation reads all of its pending artwork after a reconnect.
 */
@Component
@ConditionalOnNats
public class ArtworkEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final ArtworkAttemptEnds attemptEnds;

  @Builder
  ArtworkEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull ArtworkAttemptEnds attemptEnds) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.attemptEnds = attemptEnds;
    nats.subscribe(NatsSubject.ARTWORK_EVENTS, this::receive);
    var events = attemptEnds.events();
    events.receiveWhile(nats::isConnected);
    nats.whenReconnected(events::wakeAll);
  }

  @EventListener
  public void onResultsStored(ArtworkResultsStoredEvent event) {
    var stored = ArtworkResultsStored.newBuilder().setTargetId(event.targetId().toString());
    nats.publish(
        NatsSubject.ARTWORK_EVENTS,
        ArtworkEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setArtworkResultsStored(stored)
            .build());
  }

  private void receive(ArtworkEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case ARTWORK_RESULTS_STORED ->
          attemptEnds
              .events()
              .signal(UUID.fromString(event.getArtworkResultsStored().getTargetId()));
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }
}
