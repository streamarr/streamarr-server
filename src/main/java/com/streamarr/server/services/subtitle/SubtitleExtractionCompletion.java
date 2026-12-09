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
import java.time.Clock;
import java.time.Duration;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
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

  public CompletionHandler<SubtitleExtractionTaskRequest> handlerFor(
      SubtitleExtractionTaskRequest request, SubtitleExtractionResult result) {
    return (complete, operations) ->
        new TransactionTemplate(transactionManager)
            .executeWithoutResult(_ -> finish(request, result, complete, operations));
  }

  private void finish(
      SubtitleExtractionTaskRequest request,
      SubtitleExtractionResult result,
      ExecutionComplete complete,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    var stored = repository.lockStoredSnapshot(request.mediaFileId());
    if (stored.isEmpty()) {
      operations.remove();
      return;
    }

    if (!stored.get().equals(request.snapshot())) {
      operations.reschedule(
          complete,
          clock.instant(),
          request.toBuilder().snapshot(stored.get()).failedAttempts(0).build());
      return;
    }

    switch (result) {
      case SubtitleExtractionResult.Completed _ -> operations.remove();
      case SubtitleExtractionResult.AlreadyStored _ ->
          removeWhileStored(request, complete, operations);
      case SubtitleExtractionResult.Deferred _ ->
          retryAfter(complete, request, properties.busyWorkerRetryDelay());
      case SubtitleExtractionResult.InputsChanged _ -> retryAfter(complete, request, Duration.ZERO);
      case SubtitleExtractionResult.Failed(var failure)
          when failedAttempts(request, failure) >= MAX_FAILED_ATTEMPTS -> {
        repository.publish(failure);
        operations.remove();
      }
      case SubtitleExtractionResult.Failed(var failure) -> {
        var attempts = failedAttempts(request, failure);
        retryAfter(
            complete,
            request.toBuilder()
                .failedAttempts(attempts)
                .failedInputsDigest(failure.inputsDigest())
                .build(),
            CappedExponentialBackoff.delayAfter(attempts - 1));
      }
    }
  }

  // A request that drops a stored extraction whose files are missing finds this execution still
  // scheduled and schedules none, so the execution runs again when its extraction is gone.
  private void removeWhileStored(
      SubtitleExtractionTaskRequest request,
      ExecutionComplete complete,
      ExecutionOperations<SubtitleExtractionTaskRequest> operations) {
    if (repository.findCurrent(request.mediaFileId(), request.snapshot()).isPresent()) {
      operations.remove();
      return;
    }

    retryAfter(complete, request, Duration.ZERO);
  }

  // Counts a failure with the earlier ones only when they read the same inputs.
  private static int failedAttempts(
      SubtitleExtractionTaskRequest request, SubtitleExtraction failure) {
    if (failure.inputsDigest().equals(request.failedInputsDigest())) {
      return request.failedAttempts() + 1;
    }

    return 1;
  }

  private void retryAfter(
      ExecutionComplete complete, SubtitleExtractionTaskRequest next, Duration delay) {
    extractionTasks.reschedule(
        complete.getExecution(),
        RescheduleUpdate.toExecutionTime(clock.instant().plus(delay)).data(next).build());
  }
}
