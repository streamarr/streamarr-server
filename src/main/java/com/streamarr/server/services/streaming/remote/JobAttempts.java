package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls.storedSegmentName;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class JobAttempts {
  private static final String INITIALIZATION_SEGMENT_MISMATCH_METRIC =
      "streamarr.streaming.initialization_segment_mismatches";
  private static final String ENCODER_BACKEND_MISMATCH_METRIC =
      "streamarr.streaming.encoder_backend_mismatches";

  private final Map<UUID, ActiveJobAttempt> assignments = new ConcurrentHashMap<>();
  private final Map<UUID, TranscodeFailure> terminalFailures = new ConcurrentHashMap<>();
  // The labels of each stream session's variants whose hardware encoder failed (ADR 0044).
  private final Map<UUID, Set<String>> hardwareEncoderFailures = new ConcurrentHashMap<>();
  // Keyed by job attempt. Each entry lasts until its stream session is destroyed.
  private final Map<UUID, RefusedCopyStart> refusedCopyStarts = new ConcurrentHashMap<>();
  private final Counter initializationSegmentMismatches;
  private final Counter encoderBackendMismatches;
  private final HeldSegmentRequests heldRequests;

  JobAttempts(@NonNull HeldSegmentRequests heldRequests, @NonNull MeterRegistry meterRegistry) {
    this.heldRequests = heldRequests;
    initializationSegmentMismatches =
        Counter.builder(INITIALIZATION_SEGMENT_MISMATCH_METRIC)
            .description(
                "Initialization segment uploads refused because they differ from the one stored"
                    + " for the variant")
            .register(meterRegistry);
    encoderBackendMismatches =
        Counter.builder(ENCODER_BACKEND_MISMATCH_METRIC)
            .description(
                "Job attempts stopped because the worker reported an encoder backend other than"
                    + " the one pinned for the variant")
            .register(meterRegistry);
  }

  // Called under the registration monitor. Reserve before the send, but expose only successful
  // sends to reports and drain. A send overtaken by a drain rolls back at the membership check.
  Optional<ActiveJobAttempt> start(
      JobAttemptRoute route, VariantJob job, VariantDispatch dispatch) {
    if (!Thread.holdsLock(route)) {
      throw new IllegalStateException("Starting a job attempt requires the registration monitor");
    }

    var attempt = new ActiveJobAttempt(route, job, dispatch);
    if (assignments.putIfAbsent(attempt.id, attempt) != null) {
      return Optional.empty();
    }

    try {
      if (!attempt.send()) {
        return Optional.empty();
      }

      route.assigned.add(attempt.id);
      return Optional.of(attempt);
    } finally {
      if (!attempt.isSent()) {
        assignments.remove(attempt.id, attempt);
      }
    }
  }

  Optional<ActiveJobAttempt> activeAttempt(JobAttemptRoute route, UUID id) {
    return Optional.ofNullable(assignments.get(id))
        .filter(attempt -> attempt.route == route && attempt.isSent());
  }

  Optional<ActiveJobAttempt> assignment(UUID streamSessionId, String label, UUID id) {
    return Optional.ofNullable(assignments.get(id))
        .filter(attempt -> attempt.matches(streamSessionId, label));
  }

  private Stream<ActiveJobAttempt> on(JobAttemptRoute route) {
    return route.assigned.stream().map(id -> activeAttempt(route, id)).flatMap(Optional::stream);
  }

  int slotsInUse(JobAttemptRoute route) {
    return (int)
        on(route).filter(attempt -> !(attempt.dispatch instanceof VariantDispatch.Copy)).count();
  }

  boolean isRunning(JobAttemptRoute route, UUID streamSessionId, String label) {
    return route.withRegistrationLock(
        () -> on(route).anyMatch(attempt -> attempt.matches(streamSessionId, label)));
  }

  void stopStreamSession(JobAttemptRoute route, UUID streamSessionId) {
    route.withRegistrationLock(
        () ->
            on(route)
                .filter(
                    attempt -> fromProto(attempt.job.getStreamSessionId()).equals(streamSessionId))
                .toList()
                .forEach(this::tryStop));
  }

  boolean tryStop(ActiveJobAttempt attempt) {
    synchronized (attempt.route) {
      if (!attempt.isSent() || !claim(attempt)) {
        return false;
      }

      stopClaimed(attempt);
      return true;
    }
  }

  private void stopClaimed(ActiveJobAttempt attempt) {
    attempt.route.stopped.add(attempt.id);
    wakeHeldRequests(attempt.job);
    attempt.route.commands.stopVariant(attempt.job.getJobAttemptId());
  }

  sealed interface FailureReport {
    ReportedJobAttemptEnd end();

    record Released(ReportedJobAttemptEnd.Released end, JobFailure failure)
        implements FailureReport {}

    record Ignored(ReportedJobAttemptEnd end) implements FailureReport {}
  }

  FailureReport failJobAttempt(JobAttemptRoute route, JobAttemptFailed failed) {
    return route.withRegistrationLock(() -> claimAndClassifyFailure(route, failed));
  }

  private FailureReport claimAndClassifyFailure(JobAttemptRoute route, JobAttemptFailed failed) {
    var id = fromProto(failed.getJobAttemptId());
    var owned = activeAttempt(route, id).filter(this::claim);
    if (owned.isEmpty()) {
      return new FailureReport.Ignored(stoppedOrUnknown(route, id));
    }

    var attempt = owned.get();
    try {
      var failure = JobFailure.classify(attempt.job.getDecision(), failed);
      rememberFailure(attempt, failure);
      return new FailureReport.Released(new ReportedJobAttemptEnd.Released(attempt.job), failure);
    } finally {
      wakeHeldRequests(attempt.job);
    }
  }

  private void rememberFailure(ActiveJobAttempt attempt, JobFailure failure) {
    var stream = fromProto(attempt.job.getStreamSessionId());
    switch (failure) {
      case JobFailure.Terminal terminal -> terminalFailures.put(stream, terminal.reason());
      case JobFailure.Recovery.HARDWARE_ENCODER_FAILED -> markHardwareEncoderFailure(attempt);
      case JobFailure.Recovery.COPY_CAP_REACHED ->
          refusedCopyStarts.put(
              attempt.id, new RefusedCopyStart(stream, attempt.route.executionTargetId()));
      case JobFailure.Recovery.RETRY -> {
        // Nothing survives the attempt.
      }
    }
  }

  private void markHardwareEncoderFailure(ActiveJobAttempt attempt) {
    var job = attempt.job;
    attempt.route.encoders.recordHardwareFailure(job.getDecision().getVideo().getCodecFamily());
    hardwareEncoderFailures
        .computeIfAbsent(fromProto(job.getStreamSessionId()), _ -> ConcurrentHashMap.newKeySet())
        .add(job.getVariant().getVariantLabel());
  }

  Optional<TranscodeFailure> terminalFailure(UUID streamSessionId) {
    return Optional.ofNullable(terminalFailures.get(streamSessionId));
  }

  boolean hasHardwareEncoderFailed(UUID streamSessionId, String variantLabel) {
    return hardwareEncoderFailures.getOrDefault(streamSessionId, Set.of()).contains(variantLabel);
  }

  Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId) {
    return Optional.ofNullable(refusedCopyStarts.get(jobAttemptId)).map(RefusedCopyStart::target);
  }

  private record RefusedCopyStart(UUID streamSessionId, ExecutionTargetId target) {}

  void forgetFailures(UUID streamSessionId) {
    terminalFailures.remove(streamSessionId);
    hardwareEncoderFailures.remove(streamSessionId);
    refusedCopyStarts
        .values()
        .removeIf(refusal -> refusal.streamSessionId().equals(streamSessionId));
  }

  void clearFailures() {
    terminalFailures.clear();
    hardwareEncoderFailures.clear();
    refusedCopyStarts.clear();
  }

  ReportedJobAttemptEnd endReportedJobAttempt(JobAttemptRoute route, UUID id) {
    return route.withRegistrationLock(
        () -> endReportedJobAttempt(route, id, activeAttempt(route, id)));
  }

  ReportedJobAttemptEnd endReportedJobAttempt(
      JobAttemptRoute route, UUID id, Optional<ActiveJobAttempt> attempt) {
    return route.withRegistrationLock(
        () ->
            attempt
                .filter(expected -> expected.route == route && expected.id.equals(id))
                .flatMap(this::releaseJobAttempt)
                .<ReportedJobAttemptEnd>map(ReportedJobAttemptEnd.Released::new)
                .orElseGet(() -> stoppedOrUnknown(route, id)));
  }

  private ReportedJobAttemptEnd stoppedOrUnknown(JobAttemptRoute route, UUID id) {
    if (route.stopped.remove(id)) {
      return new ReportedJobAttemptEnd.StoppedByServer();
    }

    return new ReportedJobAttemptEnd.Unknown();
  }

  Optional<VariantJob> releaseJobAttempt(JobAttemptRoute route, UUID id) {
    return route.withRegistrationLock(
        () -> activeAttempt(route, id).flatMap(this::releaseJobAttempt));
  }

  Optional<VariantJob> releaseJobAttempt(ActiveJobAttempt attempt) {
    synchronized (attempt.route) {
      if (!claim(attempt)) {
        return Optional.empty();
      }

      wakeHeldRequests(attempt.job);
      return Optional.of(attempt.job);
    }
  }

  // A timeout may drain without the registration monitor. Release uploads before classification
  // but defer the playback wake until the failure marker is visible.
  private boolean claim(ActiveJobAttempt attempt) {
    if (!remove(attempt)) {
      return false;
    }

    attempt.releaseUploads();
    return true;
  }

  private boolean remove(ActiveJobAttempt attempt) {
    if (!assignments.remove(attempt.id, attempt)) {
      return false;
    }

    attempt.route.assigned.remove(attempt.id);
    return true;
  }

  private void wakeHeldRequests(VariantJob job) {
    heldRequests.wakeVariant(
        fromProto(job.getStreamSessionId()), job.getVariant().getVariantLabel());
  }

  // No registration monitor here. A disconnect must not wait for publication or a blocked send.
  List<VariantJob> drain(JobAttemptRoute route) {
    var drained = on(route).filter(this::remove).toList();

    try {
      drained.forEach(attempt -> wakeHeldRequests(attempt.job));
    } finally {
      drained.forEach(ActiveJobAttempt::releaseUploads);
    }

    return drained.stream().map(attempt -> attempt.job).toList();
  }

  boolean authorizesUpload(JobAttemptRoute route, SegmentUploadMetadata metadata) {
    return route.withRegistrationLock(
        () ->
            activeAttempt(route, fromProto(metadata.getJobAttemptId()))
                .filter(attempt -> attempt.authorizes(metadata))
                .isPresent());
  }

  // One upload's publication outcome with the start of the job attempt it was authorized
  // against, which an audio rendition's announcement names (#503).
  record AuthorizedPublication(SegmentPublication publication, int startSequenceNumber) {

    boolean isPublished() {
      return publication == SegmentPublication.PUBLISHED;
    }
  }

  Optional<AuthorizedPublication> publishIfStillAuthorized(
      ActiveJobAttempt attempt,
      SegmentUploadMetadata metadata,
      Supplier<SegmentPublication> publish) {
    synchronized (attempt.route) {
      if (!attempt.authorizes(metadata)
          || assignments.get(fromProto(metadata.getJobAttemptId())) != attempt) {
        return Optional.empty();
      }

      var outcome = publish.get();
      if (outcome == SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS) {
        refuseDifferingInitialization(attempt, metadata);
      }

      return Optional.of(
          new AuthorizedPublication(outcome, attempt.job.getExecution().getStartSequenceNumber()));
    }
  }

  private void refuseDifferingInitialization(
      ActiveJobAttempt attempt, SegmentUploadMetadata metadata) {
    // Stopping under the monitor that authorized this upload fences the attempt's later uploads.
    // Its initialization segment comes first (ADR 0037), so no media segment of it is published
    // yet; a concurrent disconnect may have ended it.
    var jobAttemptId = fromProto(metadata.getJobAttemptId());
    var stopped = tryStop(attempt);
    initializationSegmentMismatches.increment();
    log.warn(
        "Refused the initialization segment of job attempt {} for stream session {} because"
            + " it differs from the one stored for {}; attempt stopped: {}",
        jobAttemptId,
        fromProto(metadata.getStreamSessionId()),
        storedSegmentName(metadata),
        stopped);
  }

  sealed interface StartReportFollowUp {
    record None() implements StartReportFollowUp {}

    record WarnOfMissingEncoders() implements StartReportFollowUp {}

    record PublishHardwareEncoderFailure(VariantJob job) implements StartReportFollowUp {}
  }

  StartReportFollowUp checkReportedEncoderBackend(
      JobAttemptRoute route, JobAttemptStarted started) {
    return route.withRegistrationLock(
        () ->
            activeAttempt(route, fromProto(started.getJobAttemptId()))
                .map(attempt -> confirmEncoder(attempt, started))
                .orElseGet(StartReportFollowUp.None::new));
  }

  // Dispatch sends an encode only to a worker that advertises the variant's pinned backend, so
  // the encoder that the attempt was dispatched for is the pin.
  private StartReportFollowUp confirmEncoder(ActiveJobAttempt attempt, JobAttemptStarted started) {
    if (!(attempt.dispatch instanceof VariantDispatch.Encode(var encoder))) {
      return new StartReportFollowUp.None();
    }

    var encoders = attempt.route.encoders;
    var pinned = encoder.backend();
    var reported =
        Optional.of(started)
            .filter(JobAttemptStarted::hasEncoderBackend)
            .map(JobAttemptStarted::getEncoderBackend)
            .flatMap(RemoteEncoderBackendMapper::encoderBackend);
    if (reported.equals(Optional.of(pinned))) {
      attempt.confirmEncoder();
      return new StartReportFollowUp.None();
    }

    var softwareInPlace =
        reported.filter(backend -> encoders.isSoftwareEncoderInPlaceOf(backend, pinned));
    if (!claim(attempt)) {
      return new StartReportFollowUp.None();
    }

    var job = attempt.job;
    if (softwareInPlace.isPresent()) {
      // The variant keeps the hardware pin of its first attempt, so it continues in software in
      // a new format attempt rather than on this attempt's output.
      try {
        markHardwareEncoderFailure(attempt);
      } finally {
        stopClaimed(attempt);
      }

      log.info(
          "Worker session {} started job attempt {} on {} instead of the withdrawn {}; the"
              + " variant continues in software",
          attempt.route.workerSessionId,
          attempt.id,
          softwareInPlace.get().encoder(),
          pinned.encoder());
      return new StartReportFollowUp.PublishHardwareEncoderFailure(job);
    }

    stopClaimed(attempt);
    // The worker runs another encoder than it advertised, so no later attempt may rely on the
    // advertisement, including a replacement attempt of this variant.
    var withdrawn = encoders.withdraw(encoder);
    encoderBackendMismatches.increment();
    log.warn(
        "Stopped job attempt {} for stream session {} variant {} because the worker reported"
            + " encoder backend {} instead of the pinned {}; attempt stopped: true",
        attempt.id,
        fromProto(job.getStreamSessionId()),
        job.getVariant().getVariantLabel(),
        reported.map(EncoderBackend::encoder).orElse("none"),
        pinned.encoder());
    if (!withdrawn) {
      return new StartReportFollowUp.None();
    }

    return new StartReportFollowUp.WarnOfMissingEncoders();
  }
}
