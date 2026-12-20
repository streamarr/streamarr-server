package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Hands each notice of a finished subtitle extraction to its owner's operations, and with NATS
 * publishes it. When reading it to publish fails, the announcer reads it again at the next change.
 */
@Component
@RequiredArgsConstructor
public class PlaybackSubtitleEventListener {

  private final FinishedSubtitleExtractions finishedSubtitleExtractions;

  @EventListener
  public void onPlaybackSubtitleExtractionFinished(PlaybackSubtitleExtractionFinishedEvent event) {
    finishedSubtitleExtractions.finishedHere(event);
  }
}
