package com.streamarr.server.fixtures;

import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import java.util.concurrent.Executor;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

public final class PlaybackSubtitleBroadcasterFixture {

  /** The notices that one operation holds before the next one ends it. */
  public static final int OPERATION_BUFFER = 4;

  private PlaybackSubtitleBroadcasterFixture() {}

  /** Delivers on the broadcasting thread, so a test reads each delivery when broadcast returns. */
  public static KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      broadcasterDeliveringAtOnce() {
    return broadcasterDeliveringOn(Schedulers.immediate());
  }

  /** Hands each operation's deliveries to the executor, so a test decides when they run. */
  public static KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      broadcasterDeliveringThrough(Executor deliveries) {
    return broadcasterDeliveringOn(Schedulers.fromExecutor(deliveries));
  }

  private static KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      broadcasterDeliveringOn(Scheduler deliveries) {
    return KeyedSubscriptionBroadcaster.<UUID, PlaybackSubtitleExtractionFinishedEvent>builder()
        .field("playbackSubtitleExtractionFinished")
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(deliveries)
        .operationBuffer(OPERATION_BUFFER)
        .build();
  }
}
