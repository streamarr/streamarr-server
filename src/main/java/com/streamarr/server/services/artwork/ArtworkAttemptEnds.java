package com.streamarr.server.services.artwork;

import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import com.streamarr.server.services.concurrency.ResultEvents;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import lombok.NonNull;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Signals the target of each attempt whose primary artwork results committed to the waits for
 * primary artwork. Each wait then reads the target's stored results.
 */
@Component
public class ArtworkAttemptEnds {

  private final ResultEvents<UUID> events;

  public ArtworkAttemptEnds(@NonNull MeterRegistry meterRegistry) {
    events = new ResultEvents<>(meterRegistry, "primary_artwork");
  }

  public ResultEvents<UUID> events() {
    return events;
  }

  @EventListener
  public void onResultsStored(ArtworkResultsStoredEvent event) {
    events.signal(event.targetId());
  }

  @EventListener(ContextClosedEvent.class)
  public void onContextClosed() {
    events.beginShutdown();
  }
}
