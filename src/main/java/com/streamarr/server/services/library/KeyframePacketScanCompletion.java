package com.streamarr.server.services.library;

import com.github.kagkarlsson.scheduler.TaskRepository;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.RescheduleUpdate;
import com.streamarr.server.domain.task.KeyframePacketScanTaskRequest;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.concurrency.CappedExponentialBackoff;
import java.time.Clock;
import java.time.Duration;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ends a keyframe packet scan execution under the media file lock, which a probe publication also
 * takes, so a scan a new outcome needs is never removed.
 */
@Builder
@RequiredArgsConstructor
public class KeyframePacketScanCompletion {

  // A scan that timed out once may finish on a less busy worker. Three scans that ran without a
  // usable result show that the source cannot be scanned, so the file is encoded instead.
  private static final int MAX_FAILED_SCANS = 3;

  private final MediaFileContainerInfoRepository outcomes;
  private final PlatformTransactionManager transactionManager;
  private final Clock clock;
  private final ProbeSchedulingProperties properties;
  private final TaskRepository scanTasks;

  public CompletionHandler<KeyframePacketScanTaskRequest> handlerFor(
      KeyframePacketScanTaskRequest request, KeyframePacketScanResult result) {
    return (complete, operations) ->
        new TransactionTemplate(transactionManager)
            .executeWithoutResult(_ -> finish(request, result, complete, operations));
  }

  private void finish(
      KeyframePacketScanTaskRequest request,
      KeyframePacketScanResult result,
      ExecutionComplete complete,
      ExecutionOperations<KeyframePacketScanTaskRequest> operations) {
    var needed = outcomes.lockPacketScanInputs(request.mediaFileId());
    if (needed.isEmpty()) {
      remove(request, operations);
      return;
    }

    var inputs = needed.get();
    if (!inputs.equals(request.inputs())) {
      outcomes.saveFailedPacketScans(request.mediaFileId(), 0);
      operations.reschedule(complete, clock.instant(), withInputs(request, inputs));
      return;
    }

    switch (result) {
      case KeyframePacketScanResult.Completed _ -> remove(request, operations);
      case KeyframePacketScanResult.Deferred _ ->
          retryAfter(complete, request, properties.busyWorkerRetryDelay());
      case KeyframePacketScanResult.Failed _ -> countFailedScan(request, complete, operations);
    }
  }

  private void countFailedScan(
      KeyframePacketScanTaskRequest request,
      ExecutionComplete complete,
      ExecutionOperations<KeyframePacketScanTaskRequest> operations) {
    var failedScans = outcomes.findFailedPacketScans(request.mediaFileId()) + 1;
    if (failedScans >= MAX_FAILED_SCANS) {
      outcomes.publishKeyframePacketScanFailure(request.mediaFileId(), request.inputs());
      remove(request, operations);
      return;
    }

    outcomes.saveFailedPacketScans(request.mediaFileId(), failedScans);
    retryAfter(complete, request, CappedExponentialBackoff.delayAfter(failedScans - 1));
  }

  private void remove(
      KeyframePacketScanTaskRequest request,
      ExecutionOperations<KeyframePacketScanTaskRequest> operations) {
    outcomes.deletePacketScanRequest(request.mediaFileId());
    operations.remove();
  }

  private void retryAfter(
      ExecutionComplete complete, KeyframePacketScanTaskRequest next, Duration delay) {
    scanTasks.reschedule(
        complete.getExecution(),
        RescheduleUpdate.toExecutionTime(clock.instant().plus(delay)).data(next).build());
  }

  private static KeyframePacketScanTaskRequest withInputs(
      KeyframePacketScanTaskRequest request, ProbeInputs inputs) {
    return request.toBuilder()
        .snapshot(inputs.snapshot())
        .probeVersion(inputs.probeVersion())
        .build();
  }
}
