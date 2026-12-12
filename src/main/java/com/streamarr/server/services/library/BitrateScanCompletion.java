package com.streamarr.server.services.library;

import com.github.kagkarlsson.scheduler.TaskRepository;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.RescheduleUpdate;
import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.StreamMeasurementUnavailableReason;
import com.streamarr.server.domain.task.BitrateScanInputs;
import com.streamarr.server.domain.task.BitrateScanTaskRequest;
import com.streamarr.server.domain.task.StoredBitrateScanChunk;
import com.streamarr.server.domain.task.StreamMeasurementPublication;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.services.concurrency.CappedExponentialBackoff;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ends a bitrate scan execution under the media file lock (ADR 0054), which a probe publication
 * also takes, so a scan new inputs need is never removed. Between chunks the scan returns to the
 * scan table, so a waiting keyframe packet scan runs first.
 */
@Builder
@RequiredArgsConstructor
public class BitrateScanCompletion {

  static final String FINISHED_SCANS_METRIC = "streamarr.probes.bitrate_scans_finished";

  // Three attempts of one chunk without a result, or three scans whose chunks cannot be joined,
  // show
  // that the file cannot be measured, so the copy keeps its unmeasured cost.
  private static final int MAX_FAILED_ATTEMPTS = 3;

  private final BitrateScanRepository scans;
  private final PlatformTransactionManager transactionManager;
  private final Clock clock;
  private final ProbeSchedulingProperties properties;
  private final TaskRepository scanTasks;
  private final MeterRegistry meterRegistry;

  private record Completion(
      ExecutionComplete execution, ExecutionOperations<BitrateScanTaskRequest> operations) {}

  public CompletionHandler<BitrateScanTaskRequest> handlerFor(
      BitrateScanTaskRequest request, BitrateScanResult result) {
    return (complete, operations) ->
        new TransactionTemplate(transactionManager)
            .executeWithoutResult(
                _ -> finish(request, result, new Completion(complete, operations)));
  }

  private void finish(
      BitrateScanTaskRequest request, BitrateScanResult result, Completion completion) {
    var needed = scans.lockBitrateScanInputs(request.mediaFileId());
    if (needed.isEmpty()) {
      scans.deleteChunks(request.mediaFileId());
      completion.operations().remove();
      return;
    }

    var inputs = needed.get();
    if (!inputs.key().equals(request.key())) {
      retryAfter(completion.execution(), withInputs(request, inputs), Duration.ZERO);
      return;
    }

    if (inputs.hasInvalidSampleRate() && !(result instanceof BitrateScanResult.SourceChanged)) {
      unavailableFlac(request, FlacMeasurement.Unavailable.INVALID_SAMPLE_RATE, completion);
      return;
    }

    var attempted =
        request.flacDeferrals() == 0 ? request : request.toBuilder().flacDeferrals(0).build();
    switch (result) {
      case BitrateScanResult.Completed _ ->
          retryAfter(completion.execution(), request, Duration.ZERO);
      case BitrateScanResult.SourceChanged _ -> {
        scans.deleteChunks(request.mediaFileId());
        completion.operations().remove();
      }
      case BitrateScanResult.ChunkStored _, BitrateScanResult.AllChunksStored _ ->
          publishOrContinue(attempted, inputs, completion);
      case BitrateScanResult.Deferred _ -> defer(request, completion);
      case BitrateScanResult.Failed(var firstKeyframeInterval) ->
          countFailedChunkAttempt(attempted, firstKeyframeInterval, completion);
      case BitrateScanResult.CopyChangesPackets _ ->
          markUnavailable(
              request, StreamMeasurementUnavailableReason.COPY_CHANGES_PACKETS, completion);
    }
  }

  private void publishOrContinue(
      BitrateScanTaskRequest request, BitrateScanInputs inputs, Completion completion) {
    var chunks = scans.findChunks(request.mediaFileId(), request.key());
    var keyframeCount = inputs.positions().keyframes().size();
    if (BitrateScanChunks.coveredIntervals(chunks) < keyframeCount) {
      retryAfter(completion.execution(), request, Duration.ZERO);
      return;
    }

    var measured = publish(request, inputs, chunks);
    scans.deleteChunks(request.mediaFileId());
    if (!measured) {
      meterRegistry
          .counter(BitrateScanExecution.CHUNK_FAILURES_METRIC, "reason", "assembly")
          .increment();
      countFailedAssembly(request, completion);
      return;
    }

    countFinished("measured");
    nextScan(request, completion);
  }

  private boolean publish(
      BitrateScanTaskRequest request,
      BitrateScanInputs inputs,
      List<StoredBitrateScanChunk> chunks) {
    var keyframeCount = inputs.positions().keyframes().size();
    if (inputs.measuresFlac()) {
      return BitrateScanAssembly.assembleFlac(
              chunks, keyframeCount, inputs.flacOutputsByStreamIndex())
          .map(
              measured ->
                  scans.publishFlacMeasurement(request.mediaFileId(), request.key(), measured))
          .orElse(false);
    }

    return BitrateScanAssembly.assemble(chunks, keyframeCount)
        .map(
            measured ->
                scans.publishMeasurement(
                    StreamMeasurementPublication.builder()
                        .mediaFileId(request.mediaFileId())
                        .key(request.key())
                        .measurements(measured)
                        .build()))
        .orElse(false);
  }

  // The failed attempts belong to the chunk that starts at their keyframe interval, so a chunk that
  // was stored before its execution completed leaves the next chunk a full set of attempts.
  private void countFailedChunkAttempt(
      BitrateScanTaskRequest request, int firstKeyframeInterval, Completion completion) {
    var attempts = 1;
    if (request.failedAttempts() > 0 && request.failedKeyframeInterval() == firstKeyframeInterval) {
      attempts = request.failedAttempts() + 1;
    }

    if (attempts >= MAX_FAILED_ATTEMPTS) {
      markUnavailable(request, StreamMeasurementUnavailableReason.FAILED_ATTEMPTS, completion);
      return;
    }

    retryAfter(
        completion.execution(),
        request.toBuilder()
            .failedAttempts(attempts)
            .failedKeyframeInterval(firstKeyframeInterval)
            .build(),
        CappedExponentialBackoff.delayAfter(attempts - 1));
  }

  private void countFailedAssembly(BitrateScanTaskRequest request, Completion completion) {
    var assemblies = request.failedAssemblies() + 1;
    if (assemblies >= MAX_FAILED_ATTEMPTS) {
      markUnavailable(request, StreamMeasurementUnavailableReason.FAILED_ATTEMPTS, completion);
      return;
    }

    retryAfter(
        completion.execution(),
        request.toBuilder().failedAssemblies(assemblies).build(),
        CappedExponentialBackoff.delayAfter(assemblies - 1));
  }

  private void markUnavailable(
      BitrateScanTaskRequest request,
      StreamMeasurementUnavailableReason reason,
      Completion completion) {
    if (request.measurementVersion() == FlacOutput.MEASUREMENT_VERSION) {
      unavailableFlac(request, FlacMeasurement.Unavailable.FAILED_ATTEMPTS, completion);
      return;
    }

    scans.markMeasurementUnavailable(request.mediaFileId(), request.key(), reason);
    scans.deleteChunks(request.mediaFileId());
    countFinished(reason.name().toLowerCase(Locale.ROOT));
    nextScan(request, completion);
  }

  private void unavailableFlac(
      BitrateScanTaskRequest request, FlacMeasurement.Unavailable reason, Completion completion) {
    scans.publishFlacMeasurement(request.mediaFileId(), request.key(), reason);
    scans.deleteChunks(request.mediaFileId());
    countFinished(reason.name().toLowerCase(Locale.ROOT));
    completion.operations().remove();
  }

  // A probe cannot replace the file between packet publication and scheduling its FLAC scan.
  private void nextScan(BitrateScanTaskRequest request, Completion completion) {
    if (request.measurementVersion() == FlacOutput.MEASUREMENT_VERSION) {
      completion.operations().remove();
      return;
    }

    scans
        .lockBitrateScanInputs(request.mediaFileId())
        .ifPresentOrElse(
            next -> retryAfter(completion.execution(), withInputs(request, next), Duration.ZERO),
            completion.operations()::remove);
  }

  private void defer(BitrateScanTaskRequest request, Completion completion) {
    if (request.measurementVersion() != FlacOutput.MEASUREMENT_VERSION) {
      retryAfter(completion.execution(), request, properties.busyWorkerRetryDelay());
      return;
    }

    retryAfter(
        completion.execution(),
        request.toBuilder().flacDeferrals(request.flacDeferrals() + 1).build(),
        CappedExponentialBackoff.delayAfter(request.flacDeferrals()));
  }

  private void countFinished(String outcome) {
    meterRegistry.counter(FINISHED_SCANS_METRIC, "outcome", outcome).increment();
  }

  private void retryAfter(ExecutionComplete complete, BitrateScanTaskRequest next, Duration delay) {
    scanTasks.reschedule(
        complete.getExecution(),
        RescheduleUpdate.toExecutionTime(clock.instant().plus(delay)).data(next).build());
  }

  private static BitrateScanTaskRequest withInputs(
      BitrateScanTaskRequest request, BitrateScanInputs inputs) {
    return request.toBuilder()
        .snapshot(inputs.key().snapshot())
        .keyframePositionsDigest(inputs.key().keyframePositionsDigest())
        .measurementVersion(inputs.key().measurementVersion())
        .failedAttempts(0)
        .failedKeyframeInterval(0)
        .failedAssemblies(0)
        .flacDeferrals(0)
        .build();
  }
}
