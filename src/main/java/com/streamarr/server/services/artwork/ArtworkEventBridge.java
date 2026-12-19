package com.streamarr.server.services.artwork;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.streamarr.artwork.v1.ArtworkAttemptEnded;
import com.streamarr.artwork.v1.ArtworkEvent;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Publishes the end of each primary artwork attempt on this server instance to the other instances
 * through NATS, and signals the ends that they publish to this instance's waits for primary
 * artwork. A waiting library operation reads all of its pending artwork after a reconnect.
 */
@Component
@ConditionalOnNats
public class ArtworkEventBridge extends AbstractSchedulerListener {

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

  @Override
  public void onExecutionComplete(ExecutionComplete executionComplete) {
    ArtworkAttemptEnds.primaryTargetOf(executionComplete).ifPresent(this::publish);
  }

  private void publish(ArtworkTarget target) {
    var ended = ArtworkAttemptEnded.newBuilder().setTargetId(target.targetId().toString());
    nats.publish(
        NatsSubject.ARTWORK_EVENTS,
        ArtworkEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setArtworkAttemptEnded(ended)
            .build());
  }

  private void receive(ArtworkEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case ARTWORK_ATTEMPT_ENDED ->
          attemptEnds
              .events()
              .signal(UUID.fromString(event.getArtworkAttemptEnded().getTargetId()));
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }
}
