package com.streamarr.server.services.subtitle;

import com.github.kagkarlsson.scheduler.TaskRepository;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.RescheduleUpdate;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.concurrency.CappedExponentialBackoff;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import java.time.Clock;
import java.time.Duration;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ends a subtitle extraction execution under the media file lock, which every probe publication
 * takes. An extraction that a new outcome needs is never removed: it runs again with the new
 * snapshot. {@code extractionTasks} completes executions in the extraction scheduler's own table.
 */
@Builder
@RequiredArgsConstructor
public class SubtitleExtractionCompletion {

  // Three failed attempts store the failure, so a broken file stops taking workers.
  private static final int MAX_FAILED_ATTEMPTS = 3;

  private final SubtitleExtractionRepository repository;
  private final PlatformTransactionManager transactionManager;
  private final Clock clock;
  private final ProbeSchedulingProperties properties;
  private final TaskRepository extractionTasks;
  private final ApplicationEventPublisher eventPublisher;

  public CompletionHandler<SubtitleExtractionTaskRequest> handlerFor(
      SubtitleExtractionTaskRequest request, SubtitleExtractionResult result) {
    return (complete, operations) -> {
      var finished =
          new TransactionTemplate(transactionManager)
              .execute(_ -> finish(request, result, complete, operations));
      if (Boolean.TRUE.equals(finished)) {
        eventPublisher.publishEvent(new SubtitleExtractionFinishedEvent(request.mediaFileId()));
      }
    };
  }

  // Whether the execution ended with a stored outcome of the request's snapshot.
  private boolean finish(
      SubtitleExtractionTaskRequest request,
      SubtitleExtractionResult result,
      ExecutionComplete complete,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    var stored = repository.lockStoredSnapshot(request.mediaFileId());
    if (stored.isEmpty()) {
      operations.remove();
      return false;
    }

    if (!stored.get().equals(request.snapshot())) {
      operations.reschedule(
          complete,
          clock.instant(),
          request.toBuilder().snapshot(stored.get()).failedAttempts(0).build());
      return false;
    }

    return switch (result) {
      case SubtitleExtractionResult.Completed _ -> {
        operations.remove();
        yield true;
      }
      // Announced, its request would read the same stored probe outcome and run again at once.
      // The media file's next probe publication requests its extraction.
      case SubtitleExtractionResult.SourceChanged _ -> {
        operations.remove();
        yield false;
      }
      case SubtitleExtractionResult.AlreadyStored _ ->
          removeWhileStored(request, complete, operations);
      case SubtitleExtractionResult.Deferred _ ->
          retryAfter(complete, request, properties.busyWorkerRetryDelay());
      case SubtitleExtractionResult.InputsChanged _ -> retryAfter(complete, request, Duration.ZERO);
      case SubtitleExtractionResult.Failed(var failure)
          when failedAttempts(request, failure) >= MAX_FAILED_ATTEMPTS -> {
        repository.publish(failure);
        operations.remove();
        yield true;
      }
      case SubtitleExtractionResult.Failed(var failure) -> {
        var attempts = failedAttempts(request, failure);
        yield retryAfter(
            complete,
            request.toBuilder()
                .failedAttempts(attempts)
                .failedInputsDigest(failure.inputsDigest())
                .build(),
            CappedExponentialBackoff.delayAfter(attempts - 1));
      }
    };
  }

  // A request that drops a stored extraction whose files are missing finds this execution still
  // scheduled and schedules none, so the execution runs again when its extraction is gone.
  private boolean removeWhileStored(
      SubtitleExtractionTaskRequest request,
      ExecutionComplete complete,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    if (repository.findCurrent(request.mediaFileId(), request.snapshot()).isPresent()) {
      operations.remove();
      return true;
    }

    return retryAfter(complete, request, Duration.ZERO);
  }

  // Counts a failure with the earlier ones only when they read the same inputs.
  private static int failedAttempts(
      SubtitleExtractionTaskRequest request, SubtitleExtraction failure) {
    if (failure.inputsDigest().equals(request.failedInputsDigest())) {
      return request.failedAttempts() + 1;
    }

    return 1;
  }

  // The extraction runs again, so it has not finished.
  private boolean retryAfter(
      ExecutionComplete complete, SubtitleExtractionTaskRequest next, Duration delay) {
    extractionTasks.reschedule(
        complete.getExecution(),
        RescheduleUpdate.toExecutionTime(clock.instant().plus(delay)).data(next).build());
    return false;
  }
}
