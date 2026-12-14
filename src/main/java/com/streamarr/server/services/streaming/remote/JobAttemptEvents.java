package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.remote.JobAttempts.FailureReport;
import com.streamarr.server.services.streaming.remote.JobAttempts.StartReportFollowUp;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptProgress;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

@Slf4j
final class JobAttemptEvents {
  private static final String UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC =
      "streamarr.streaming.unknown_job_attempt_reports";

  private static final String TERMINAL_JOB_ATTEMPT_FAILURES_METRIC =
      "streamarr.streaming.terminal_job_attempt_failures";

  private final Counter unknownJobAttemptReports;
  private final LiveWorkerConnectionRegistry registry;
  private final JobAttempts jobAttempts;
  private final HeldSegmentRequests heldRequests;
  private final ApplicationEventPublisher eventPublisher;
  private final MeterRegistry meterRegistry;

  @Builder
  JobAttemptEvents(
      @NonNull LiveWorkerConnectionRegistry registry,
      @NonNull JobAttempts jobAttempts,
      @NonNull HeldSegmentRequests heldRequests,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull MeterRegistry meterRegistry) {
    this.registry = registry;
    this.jobAttempts = jobAttempts;
    this.heldRequests = heldRequests;
    this.eventPublisher = eventPublisher;
    this.meterRegistry = meterRegistry;
    unknownJobAttemptReports =
        Counter.builder(UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC)
            .description(
                "Reports that a job attempt completed, stopped or failed, for a job attempt that"
                    + " the worker's current session neither runs nor was told to stop")
            .register(meterRegistry);
  }

  ReportedJobAttemptEnd failJobAttempt(
      UUID workerId, UUID workerSessionId, JobAttemptFailed failed) {
    var report = acceptJobAttemptFailure(workerId, workerSessionId, failed);
    countIfUnknown(report.end());
    if (report instanceof FailureReport.Released(var end, var failure)) {
      publishFailure(end.job(), failure);
    }

    return report.end();
  }

  private void publishFailure(VariantJob job, JobFailure failure) {
    switch (failure) {
      case JobFailure.Terminal terminal -> publishTerminalFailure(job, terminal);
      case JobFailure.Recovery.HARDWARE_ENCODER_FAILED -> publishHardwareEncoderFailedEvent(job);
      case JobFailure.Recovery.RETRY, JobFailure.Recovery.COPY_CAP_REACHED -> {
        // The request that wakes handles recovery without an event.
      }
    }
  }

  private void publishHardwareEncoderFailedEvent(VariantJob job) {
    eventPublisher.publishEvent(
        HardwareEncoderFailedEvent.builder()
            .streamSessionId(fromProto(job.getStreamSessionId()))
            .jobAttemptId(fromProto(job.getJobAttemptId()))
            .variantLabel(job.getVariant().getVariantLabel())
            .build());
  }

  private void publishTerminalFailure(VariantJob job, JobFailure.Terminal failure) {
    meterRegistry
        .counter(
            TERMINAL_JOB_ATTEMPT_FAILURES_METRIC,
            "reason",
            failure.reason().name().toLowerCase(Locale.ROOT))
        .increment();
    var streamSessionId = fromProto(job.getStreamSessionId());
    var jobAttemptId = fromProto(job.getJobAttemptId());
    var variantLabel = job.getVariant().getVariantLabel();
    log.warn(
        "Job attempt {} of variant {} of stream session {} failed with {}, which a replacement"
            + " attempt would repeat",
        jobAttemptId,
        variantLabel,
        streamSessionId,
        failure.reason());
    switch (failure) {
      case JobFailure.Copy.OUTPUT_MISMATCH ->
          eventPublisher.publishEvent(
              new VideoCopyOutputMismatchEvent(streamSessionId, jobAttemptId, variantLabel));
      case JobFailure.Copy.DOLBY_VISION_CONVERSION_FAILED ->
          eventPublisher.publishEvent(
              new DolbyVisionConversionFailedEvent(streamSessionId, jobAttemptId, variantLabel));
      case JobFailure.MissingSamples(var indexes, var videoOrMultiplexed) ->
          eventPublisher.publishEvent(
              CopiedStreamsWithoutSamplesEvent.builder()
                  .streamSessionId(streamSessionId)
                  .jobAttemptId(jobAttemptId)
                  .variantLabel(variantLabel)
                  .streamIndexes(indexes)
                  .namesCopiedVideoOrMultiplexedTrack(videoOrMultiplexed)
                  .build());
      case JobFailure.General(var reason) ->
          eventPublisher.publishEvent(
              TerminalTranscodeFailureEvent.builder()
                  .streamSessionId(streamSessionId)
                  .jobAttemptId(jobAttemptId)
                  .variantLabel(variantLabel)
                  .failure(reason)
                  .build());
    }
  }

  private FailureReport acceptJobAttemptFailure(
      UUID workerId, UUID workerSessionId, JobAttemptFailed failed) {
    return registry.withRegistryLock(
        () ->
            registry
                .currentConnection(workerId, workerSessionId)
                .map(connection -> jobAttempts.failJobAttempt(connection, failed))
                .orElseGet(() -> new FailureReport.Ignored(new ReportedJobAttemptEnd.Unknown())));
  }

  /**
   * Ends the job attempt a worker reports completed or stopped. A report for an attempt the server
   * told to stop is expected, and a failure report can stand in for it ({@link #failJobAttempt});
   * any other report for an attempt the session does not run counts as unknown.
   */
  ReportedJobAttemptEnd endReportedJobAttempt(
      UUID workerId, UUID workerSessionId, UUID jobAttemptId) {
    var end =
        registry
            .currentConnection(workerId, workerSessionId)
            .map(connection -> jobAttempts.endReportedJobAttempt(connection, jobAttemptId))
            .orElseGet(ReportedJobAttemptEnd.Unknown::new);
    countIfUnknown(end);
    return end;
  }

  /**
   * Ends the job attempt that a worker reports completed, after publishing its completion. A held
   * request that the end wakes therefore finds what the completion showed, such as a copy that ran
   * short (ADR 0052).
   */
  ReportedJobAttemptEnd completeReportedJobAttempt(
      UUID workerId, UUID workerSessionId, JobAttemptCompleted completed) {
    var jobAttemptId = fromProto(completed.getJobAttemptId());
    var attempt =
        registry
            .currentConnection(workerId, workerSessionId)
            .flatMap(connection -> jobAttempts.activeAttempt(connection, jobAttemptId));
    attempt.ifPresent(active -> publishCompletion(active.job, completed));
    var end =
        registry
            .currentConnection(workerId, workerSessionId)
            .map(connection -> jobAttempts.endReportedJobAttempt(connection, jobAttemptId, attempt))
            .orElseGet(ReportedJobAttemptEnd.Unknown::new);
    countIfUnknown(end);
    // A seek can stop the job attempt while its completion is published, so its end wakes no
    // request; the completion still answers held audio rendition requests (ADR 0043).
    attempt.ifPresent(
        active -> heldRequests.wakeAudioRenditions(fromProto(active.job.getStreamSessionId())));
    return end;
  }

  /**
   * Publishes a running job attempt's progress, which the worker sends only when a value of the
   * report has grown: the output's end, or the bytes read where the output cannot grow. A report
   * for an attempt that the current session does not run is ignored.
   */
  void reportProgress(UUID workerId, UUID workerSessionId, JobAttemptProgress progress) {
    registry
        .currentConnection(workerId, workerSessionId)
        .flatMap(
            connection ->
                jobAttempts.activeAttempt(connection, fromProto(progress.getJobAttemptId())))
        .map(attempt -> attempt.job)
        .ifPresent(
            job ->
                publishProgress(
                    job.getStreamSessionId(),
                    job.getJobAttemptId(),
                    job.getVariant().getVariantLabel()));
  }

  // A held request's pass re-measures its stall deadline and counts as an access of the stream
  // session, so progress on a long merged segment wakes the requests held on the variant. The
  // synchronous event restarts the stall clock first, so a woken pass never sees the old deadline.
  void publishProgress(Uuid streamSessionId, Uuid jobAttemptId, String variantLabel) {
    eventPublisher.publishEvent(
        JobAttemptProgressedEvent.builder()
            .streamSessionId(fromProto(streamSessionId))
            .jobAttemptId(fromProto(jobAttemptId))
            .variantLabel(variantLabel)
            .build());
    heldRequests.wakeVariant(fromProto(streamSessionId), variantLabel);
  }

  private void publishCompletion(VariantJob job, JobAttemptCompleted completed) {
    eventPublisher.publishEvent(
        JobAttemptCompletedEvent.builder()
            .streamSessionId(fromProto(job.getStreamSessionId()))
            .jobAttemptId(fromProto(job.getJobAttemptId()))
            .variantLabel(job.getVariant().getVariantLabel())
            .startSequenceNumber(job.getExecution().getStartSequenceNumber())
            .sourceEndedEarly(sourceEndedEarly(completed))
            .streamEnds(streamEnds(completed))
            .build());
  }

  // A stream end is a well-formed, non-negative protobuf duration; the server ignores any other.
  private static List<SourceStreamEnd> streamEnds(JobAttemptCompleted completed) {
    return completed.getStreamEndsList().stream()
        .filter(end -> end.hasStreamIndex() && end.hasEndTime())
        .filter(end -> end.getEndTime().getSeconds() >= 0)
        .filter(
            end -> end.getEndTime().getNanos() >= 0 && end.getEndTime().getNanos() < 1_000_000_000)
        .map(
            end ->
                new SourceStreamEnd(
                    end.getStreamIndex(),
                    Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos())))
        .toList();
  }

  // The worker always names the last segment with source media in its report.
  private static Optional<SourceEndedEarly> sourceEndedEarly(JobAttemptCompleted completed) {
    if (!completed.hasSourceEndedEarly()) {
      return Optional.empty();
    }

    var report = completed.getSourceEndedEarly();
    return Optional.of(
        new SourceEndedEarly(
            report.getLastSegmentWithSourceMedia(),
            report.getStreamIndexesWithMediaAfterLastSegmentList()));
  }

  private void countIfUnknown(ReportedJobAttemptEnd end) {
    if (end instanceof ReportedJobAttemptEnd.Unknown) {
      unknownJobAttemptReports.increment();
    }
  }

  void checkReportedEncoderBackend(UUID workerId, UUID workerSessionId, JobAttemptStarted started) {
    registry
        .currentConnection(workerId, workerSessionId)
        .ifPresent(connection -> followUpStartReport(connection, started));
  }

  private void followUpStartReport(WorkerConnection connection, JobAttemptStarted started) {
    switch (jobAttempts.checkReportedEncoderBackend(connection, started)) {
      case StartReportFollowUp.None _ -> {
        // The attempt runs its pinned encoder, or no encoder was withdrawn.
      }
      case StartReportFollowUp.WarnOfMissingEncoders _ -> connection.warnIfMissingEncoders();
      case StartReportFollowUp.PublishHardwareEncoderFailure(var job) ->
          publishHardwareEncoderFailedEvent(job);
    }
  }
}
