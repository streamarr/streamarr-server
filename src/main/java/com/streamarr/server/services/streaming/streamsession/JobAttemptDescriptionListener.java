package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import lombok.NonNull;
import org.springframework.context.event.EventListener;

/**
 * Describes a stream session's job attempts again after its player reported a position. The report
 * holds a database transaction open, so another thread writes to the worker.
 */
public class JobAttemptDescriptionListener implements AutoCloseable {

  private final ProducerLifecycleService producerLifecycle;
  private final Executor executor;
  private final Optional<ExecutorService> owned;

  public JobAttemptDescriptionListener(@NonNull ProducerLifecycleService producerLifecycle) {
    this.producerLifecycle = producerLifecycle;
    var threads = Executors.newVirtualThreadPerTaskExecutor();
    executor = threads;
    owned = Optional.of(threads);
  }

  public JobAttemptDescriptionListener(
      @NonNull ProducerLifecycleService producerLifecycle, @NonNull Executor executor) {
    this.producerLifecycle = producerLifecycle;
    this.executor = executor;
    owned = Optional.empty();
  }

  @EventListener
  public void onStreamSessionTimelineReported(@NonNull StreamSessionTimelineReportedEvent event) {
    producerLifecycle.viewerReported(event.registration());
    try {
      executor.execute(() -> producerLifecycle.describeJobAttempts(event.registration()));
    } catch (RejectedExecutionException _) {
      // The server shuts down, which ends its worker sessions.
    }
  }

  @Override
  public void close() {
    owned.ifPresent(ExecutorService::shutdownNow);
  }
}
