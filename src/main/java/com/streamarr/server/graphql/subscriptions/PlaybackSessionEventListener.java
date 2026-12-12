package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class PlaybackSessionEventListener {

  private final KeyedSubscriptionBroadcaster<UUID, PlaybackSessionChangedEvent> changes;

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onPlaybackSessionChanged(PlaybackSessionChangedEvent event) {
    if (event.change() == PlaybackSessionChangedEvent.Change.PLAYBACK) {
      changes.broadcast(event.playbackSessionId(), event);
    }
  }
}
