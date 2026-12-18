package com.streamarr.server.fixtures;

import com.streamarr.server.graphql.subscriptions.KeyedSubscriptionBroadcaster;
import com.streamarr.server.graphql.subscriptions.PlaybackSessionChanges;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.Executor;
import reactor.core.scheduler.Schedulers;

public final class PlaybackSessionBroadcasterFixture {

  private PlaybackSessionBroadcasterFixture() {}

  public static KeyedSubscriptionBroadcaster<
          PlaybackSessionChanges.Audience, PlaybackSessionChanges.Notice>
      changesThrough(Executor deliveries) {
    return KeyedSubscriptionBroadcaster
        .<PlaybackSessionChanges.Audience, PlaybackSessionChanges.Notice>builder()
        .field("playbackSessionChanged")
        .meterRegistry(new SimpleMeterRegistry())
        .deliveryScheduler(Schedulers.fromExecutor(deliveries))
        .operationBuffer(PlaybackSubtitleBroadcasterFixture.OPERATION_BUFFER)
        .build();
  }
}
