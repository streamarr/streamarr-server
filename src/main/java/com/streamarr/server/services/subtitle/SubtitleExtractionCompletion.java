package com.streamarr.server.services.subtitle;

import com.github.kagkarlsson.scheduler.TaskRepository;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.RescheduleUpdate;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.task.SubtitleExtractionFailures;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.concurrency.CappedExponentialBackoff;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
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
      remove(request, operations);
      return false;
    }

    if (!stored.get().equals(request.snapshot())) {
      repository.saveFailures(request.mediaFileId(), SubtitleExtractionFailures.NONE);
      operations.reschedule(
          complete, clock.instant(), request.toBuilder().snapshot(stored.get()).build());
      return false;
    }

    return switch (result) {
      case SubtitleExtractionResult.Completed _ -> {
        remove(request, operations);
        yield true;
      }
      // Announced, its request would read the same stored probe outcome and run again at once.
      // The media file's next probe publication requests its extraction.
      case SubtitleExtractionResult.SourceChanged _ -> {
        remove(request, operations);
        yield false;
      }
      case SubtitleExtractionResult.AlreadyStored _ ->
          removeWhileStored(request, complete, operations);
      case SubtitleExtractionResult.Deferred _ ->
          retryAfter(complete, request, properties.busyWorkerRetryDelay());
      case SubtitleExtractionResult.InputsChanged _ -> retryAfter(complete, request, Duration.ZERO);
      case SubtitleExtractionResult.Failed(var failure) ->
          countFailedAttempt(request, failure, complete, operations);
    };
  }

  // A request that drops a stored extraction whose files are missing finds this execution still
  // scheduled and schedules none, so the execution runs again when its extraction is gone.
  private boolean removeWhileStored(
      SubtitleExtractionTaskRequest request,
      ExecutionComplete complete,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    if (repository.findCurrent(request.mediaFileId(), request.snapshot()).isPresent()) {
      remove(request, operations);
      return true;
    }

    return retryAfter(complete, request, Duration.ZERO);
  }

  private boolean countFailedAttempt(
      SubtitleExtractionTaskRequest request,
      SubtitleExtraction failure,
      ExecutionComplete complete,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    var attempts = failedAttempts(repository.findFailures(request.mediaFileId()), failure);
    if (attempts >= MAX_FAILED_ATTEMPTS) {
      repository.publish(failure);
      remove(request, operations);
      return true;
    }

    repository.saveFailures(
        request.mediaFileId(),
        new SubtitleExtractionFailures(attempts, Optional.of(failure.inputsDigest())));
    return retryAfter(complete, request, CappedExponentialBackoff.delayAfter(attempts - 1));
  }

  // Counts a failure with the earlier ones only when they read the same inputs.
  private static int failedAttempts(
      SubtitleExtractionFailures failures, SubtitleExtraction failure) {
    if (failures.failedInputsDigest().filter(failure.inputsDigest()::equals).isPresent()) {
      return failures.failedAttempts() + 1;
    }

    return 1;
  }

  private void remove(
      SubtitleExtractionTaskRequest request,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    repository.deleteRequest(request.mediaFileId());
    operations.remove();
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
