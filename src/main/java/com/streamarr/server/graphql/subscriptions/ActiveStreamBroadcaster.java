package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.graphql.dto.ActiveStreamChangeDto;
import com.streamarr.server.properties.SubscriptionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.Getter;
import org.springframework.stereotype.Component;
import reactor.core.scheduler.Scheduler;

/** The broadcaster of activeStreamsChanged. */
@Getter
@Component
public class ActiveStreamBroadcaster implements NatsFedOperations {

  private final SubscriptionBroadcaster<ActiveStreamChangeDto> changes;

  public ActiveStreamBroadcaster(
      MeterRegistry meterRegistry, Scheduler deliveryScheduler, SubscriptionProperties properties) {
    this.changes =
        SubscriptionBroadcaster.<ActiveStreamChangeDto>builder()
            .field("activeStreamsChanged")
            .meterRegistry(meterRegistry)
            .deliveryScheduler(deliveryScheduler)
            .operationBuffer(properties.operationBuffer())
            .build();
  }

  @Override
  public void endForMissedChanges() {
    changes.endForMissedChanges();
  }
}
