package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptEndedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptStartConfirmedEvent;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import lombok.NonNull;
import org.springframework.context.event.EventListener;

/**
 * Sends the viewer's status again after the player reported a position, or a job attempt of the
 * stream session started, advanced or ended. The caller can hold a database transaction, a lock
 * around all worker sessions or a worker's next report, so another thread writes to the workers.
 */
public class ViewerStatusListener implements AutoCloseable {

  private final ProducerLifecycleService producerLifecycle;
  private final Executor executor;
  private final Optional<ExecutorService> owned;

  public ViewerStatusListener(@NonNull ProducerLifecycleService producerLifecycle) {
    this.producerLifecycle = producerLifecycle;
    var threads = Executors.newVirtualThreadPerTaskExecutor();
    executor = threads;
    owned = Optional.of(threads);
  }

  public ViewerStatusListener(
      @NonNull ProducerLifecycleService producerLifecycle, @NonNull Executor executor) {
    this.producerLifecycle = producerLifecycle;
    this.executor = executor;
    owned = Optional.empty();
  }

  @EventListener
  public void onStreamSessionTimelineReported(@NonNull StreamSessionTimelineReportedEvent event) {
    producerLifecycle.viewerReported(event.registration());
    sendUpdates(event.registration());
  }

  /** The left variant's worker may stop it once the requested variant runs (ADR 0137). */
  @EventListener
  public void onJobAttemptStartConfirmed(@NonNull JobAttemptStartConfirmedEvent event) {
    sendUpdates(event.registration());
  }

  /** Corrects a position that only the time has changed, also when the player sends nothing. */
  @EventListener
  public void onJobAttemptProgressed(@NonNull JobAttemptProgressedEvent event) {
    sendUpdates(event.registration());
  }

  @EventListener
  public void onJobAttemptEnded(@NonNull JobAttemptEndedEvent event) {
    sendUpdates(event.registration());
  }

  private void sendUpdates(StreamSessionRegistration registration) {
    try {
      executor.execute(() -> producerLifecycle.sendViewerStatus(registration));
    } catch (RejectedExecutionException _) {
      // The server shuts down, which ends its worker sessions.
    }
  }

  @Override
  public void close() {
    owned.ifPresent(ExecutorService::shutdownNow);
  }
}
