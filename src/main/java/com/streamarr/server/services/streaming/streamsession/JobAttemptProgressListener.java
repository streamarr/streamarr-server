package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptStartConfirmedEvent;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;

/** Tells the lifecycle that a worker started a job attempt, and each time that it advanced. */
@RequiredArgsConstructor
public class JobAttemptProgressListener {

  @NonNull private final ProducerLifecycleService producerLifecycle;

  @EventListener
  public void onJobAttemptStartConfirmed(@NonNull JobAttemptStartConfirmedEvent event) {
    producerLifecycle.confirmStart(
        event.registration(), event.variantLabel(), event.jobAttemptId());
  }

  /**
   * A producer of a long merged segment, or one whose FFmpeg reads the source without writing, is
   * not taken for stalled while it works (ADR 0037).
   */
  @EventListener
  public void onJobAttemptProgressed(@NonNull JobAttemptProgressedEvent event) {
    producerLifecycle.restartStallClock(
        event.registration(), event.variantLabel(), event.jobAttemptId());
  }
}
