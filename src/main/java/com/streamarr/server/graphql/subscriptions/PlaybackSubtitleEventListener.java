package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Passes each notice of a finished subtitle extraction to the operations of its playback session
 * without reading: each subscriber reads the playback session on a delivery thread.
 */
@Component
@RequiredArgsConstructor
public class PlaybackSubtitleEventListener {

  private final KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      playbackSubtitleExtractionFinishedBroadcaster;

  @EventListener
  public void onPlaybackSubtitleExtractionFinished(PlaybackSubtitleExtractionFinishedEvent event) {
    playbackSubtitleExtractionFinishedBroadcaster.broadcast(event.playbackSessionId(), event);
  }
}
