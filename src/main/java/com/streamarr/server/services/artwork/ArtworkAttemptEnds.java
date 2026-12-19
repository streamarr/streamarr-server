package com.streamarr.server.services.artwork;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.streamarr.server.domain.media.ArtworkPriority;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.services.concurrency.ResultEvents;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Signals the end of each primary artwork attempt, keyed by target, to the waits for primary
 * artwork. db-scheduler calls the listener after the attempt's results and completion are saved.
 */
@Component
public class ArtworkAttemptEnds extends AbstractSchedulerListener {

  private final ResultEvents<UUID> events;

  public ArtworkAttemptEnds(@NonNull MeterRegistry meterRegistry) {
    events = new ResultEvents<>(meterRegistry, "primary_artwork");
  }

  public ResultEvents<UUID> events() {
    return events;
  }

  @Override
  public void onExecutionComplete(ExecutionComplete executionComplete) {
    primaryTargetOf(executionComplete).ifPresent(target -> events.signal(target.targetId()));
  }

  @EventListener(ContextClosedEvent.class)
  public void onContextClosed() {
    events.beginShutdown();
  }

  // Every scheduler calls every listener, so only primary artwork steps carry a primary target.
  static Optional<ArtworkTarget> primaryTargetOf(ExecutionComplete executionComplete) {
    if (executionComplete.getExecution().taskInstance.getData() instanceof ArtworkTarget target
        && ArtworkPriority.of(target.targetType()) == ArtworkPriority.PRIMARY) {
      return Optional.of(target);
    }

    return Optional.empty();
  }
}
