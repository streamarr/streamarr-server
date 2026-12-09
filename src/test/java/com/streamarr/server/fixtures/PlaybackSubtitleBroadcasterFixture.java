package com.streamarr.server.fixtures;

import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import reactor.core.scheduler.Schedulers;

public final class PlaybackSubtitleBroadcasterFixture {

  private PlaybackSubtitleBroadcasterFixture() {}

  /** Delivers on the broadcasting thread, so a test reads each delivery when broadcast returns. */
  public static KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      broadcasterDeliveringAtOnce() {
    return KeyedSubscriptionBroadcaster.<UUID, PlaybackSubtitleExtractionFinishedEvent>builder()
        .field("playbackSubtitleExtractionFinished")
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(Schedulers.immediate())
        .operationBuffer(4)
        .build();
  }
}
