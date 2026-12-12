package com.streamarr.server.fixtures;

import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import java.util.concurrent.Executor;
import reactor.core.scheduler.Schedulers;

public final class PlaybackSessionBroadcasterFixture {

  private PlaybackSessionBroadcasterFixture() {}

  public static KeyedSubscriptionBroadcaster<UUID, PlaybackSessionChangedEvent> changesThrough(
      Executor deliveries) {
    return KeyedSubscriptionBroadcaster.<UUID, PlaybackSessionChangedEvent>builder()
        .field("playbackSessionChanged")
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(Schedulers.fromExecutor(deliveries))
        .operationBuffer(PlaybackSubtitleBroadcasterFixture.OPERATION_BUFFER)
        .build();
  }
}
