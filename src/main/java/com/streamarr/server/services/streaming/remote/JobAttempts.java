package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls.storedSegmentName;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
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
  private final Map<StreamSessionRegistration, TranscodeFailure> terminalFailures =
      new ConcurrentHashMap<>();
  // The labels of each stream session's variants whose hardware encoder failed (ADR 0044).
  private final Map<StreamSessionRegistration, Set<String>> hardwareEncoderFailures =
      new ConcurrentHashMap<>();
  // Keyed by job attempt. Each entry lasts until its stream session is destroyed.
  private final Map<UUID, RefusedStart> refusedCopyStarts = new ConcurrentHashMap<>();
  // Keyed by job attempt. Each entry lasts until recovery takes it or its stream session is
  // destroyed.
  private final Map<UUID, RefusedStart> refusedEncodeStarts = new ConcurrentHashMap<>();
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

  // Called under the registration monitor. A stop that finds the reserved attempt waits for its
  // send. The drain skips it, so a send overtaken by a drain rolls back at the membership check.
  JobDispatch start(JobAttemptRoute route, StreamSessionJob job, VariantDispatch dispatch) {
    var attempt = new ActiveJobAttempt(route, job, dispatch);
    var started = false;
    try {
      var refusal = attempt.start(() -> assignments.putIfAbsent(attempt.id, attempt) == null);
      started = refusal.isEmpty();
      return refusal
          .<JobDispatch>map(JobDispatch.Refused::new)
          .orElseGet(() -> new JobDispatch.Dispatched(attempt.id, dispatch));
    } finally {
      if (!started) {
        assignments.remove(attempt.id, attempt);
      }
    }
  }

  Optional<ActiveJobAttempt> activeAttempt(JobAttemptRoute route, UUID id) {
    return Optional.ofNullable(assignments.get(id))
        .filter(attempt -> attempt.route == route && attempt.isRunning());
  }

  // Under the registration monitor, so a report waits for a start that is being sent.
  private Optional<ActiveJobAttempt> registered(JobAttemptRoute route, UUID id) {
    return route.withRegistrationLock(
        () -> Optional.ofNullable(assignments.get(id)).filter(attempt -> attempt.route == route));
  }

  Optional<ActiveJobAttempt> assignment(
      StreamSessionRegistration registration, String label, UUID id) {
    return Optional.ofNullable(assignments.get(id))
        .filter(attempt -> attempt.matches(registration, label));
  }

  private Stream<ActiveJobAttempt> on(JobAttemptRoute route) {
    return assignments.values().stream().filter(attempt -> attempt.route == route);
  }

  int slotsInUse(JobAttemptRoute route) {
    return (int)
        on(route)
            .filter(ActiveJobAttempt::isRunning)
            .filter(attempt -> !(attempt.dispatch instanceof VariantDispatch.Copy))
            .count();
  }

  /** The routes of the variant's running job attempts, current or not, including ending ones. */
  Stream<JobAttemptRoute> runningRoutes(StreamSessionRegistration registration, String label) {
    return assignments.values().stream()
        .filter(attempt -> attempt.matches(registration, label) && attempt.holdsItsVariant())
        .map(attempt -> attempt.route);
  }

  void stopStreamSession(JobAttemptRoute route, StreamSessionRegistration registration) {
    route
        .withRegistrationLock(
            () -> on(route).filter(attempt -> attempt.belongsTo(registration)).toList())
        .forEach(this::tryStop);
  }

  boolean tryStop(ActiveJobAttempt attempt) {
    return tryStopIf(attempt, () -> true);
  }

  boolean tryStopIf(ActiveJobAttempt attempt, BooleanSupplier condition) {
    return stopIf(attempt, condition) == ActiveJobAttempt.StopOutcome.STOPPED;
  }

  private ActiveJobAttempt.StopOutcome stopIf(ActiveJobAttempt attempt, BooleanSupplier condition) {
    var outcome = attempt.stopIf(condition);
    if (outcome == ActiveJobAttempt.StopOutcome.STOPPED) {
      attempt.releaseUploads();
      wakeHeldRequests(attempt);
    }

    return outcome;
  }

  sealed interface FailureReport {
    ReportedJobAttemptEnd end();

    record Released(ReportedJobAttemptEnd.Released end, JobFailure failure)
        implements FailureReport {}

    record Ignored(ReportedJobAttemptEnd end) implements FailureReport {}
  }

  FailureReport failJobAttempt(JobAttemptRoute route, JobAttemptFailed failed) {
    return registered(route, fromProto(failed.getJobAttemptId()))
        .map(attempt -> fail(attempt, failed))
        .orElseGet(() -> new FailureReport.Ignored(new ReportedJobAttemptEnd.Unknown()));
  }

  private FailureReport fail(ActiveJobAttempt attempt, JobAttemptFailed failed) {
    var claimed = attempt.claimEnd();
    if (claimed != ActiveJobAttempt.State.RUNNING) {
      forget(attempt, claimed);
      return new FailureReport.Ignored(endOfNoRunningAttempt(claimed));
    }

    attempt.releaseUploads();
    try {
      var failure = JobFailure.classify(attempt.job.getDecision(), failed);
      rememberFailure(attempt, failure);
      return new FailureReport.Released(new ReportedJobAttemptEnd.Released(attempt), failure);
    } finally {
      forget(attempt, claimed);
      wakeHeldRequests(attempt);
    }
  }

  private void rememberFailure(ActiveJobAttempt attempt, JobFailure failure) {
    var stream = attempt.registration;
    switch (failure) {
      case JobFailure.Terminal terminal -> terminalFailures.put(stream, terminal.reason());
      case JobFailure.Recovery.HARDWARE_ENCODER_FAILED ->
          markHardwareEncoderFailureIf(attempt, () -> true);
      case JobFailure.Recovery.COPY_CAP_REACHED ->
          refusedCopyStarts.put(
              attempt.id, new RefusedStart(stream, attempt.route.executionTargetId()));
      case JobFailure.Recovery.ENCODE_CAP_REACHED ->
          refusedEncodeStarts.put(
              attempt.id, new RefusedStart(stream, attempt.route.executionTargetId()));
      case JobFailure.Recovery.RETRY -> {
        // Nothing survives the attempt.
      }
    }
  }

  // Answers whether it recorded this failure. The condition and the record are one step for
  // forgetFailures, which removes the same entry.
  private boolean markHardwareEncoderFailureIf(
      ActiveJobAttempt attempt, BooleanSupplier condition) {
    var job = attempt.job;
    attempt.route.encoders.recordHardwareFailure(job.getDecision().getVideo().getCodecFamily());
    var recorded = new AtomicBoolean();
    hardwareEncoderFailures.compute(
        attempt.registration,
        (_, labels) -> {
          if (!condition.getAsBoolean()) {
            return labels;
          }

          recorded.set(true);
          return withLabel(labels, job.getVariant().getVariantLabel());
        });
    return recorded.get();
  }

  private static Set<String> withLabel(Set<String> labels, String label) {
    var added = labels == null ? ConcurrentHashMap.<String>newKeySet() : labels;
    added.add(label);
    return added;
  }

  Optional<TranscodeFailure> terminalFailure(StreamSessionRegistration registration) {
    return Optional.ofNullable(terminalFailures.get(registration));
  }

  boolean hasHardwareEncoderFailed(StreamSessionRegistration registration, String variantLabel) {
    return hardwareEncoderFailures.getOrDefault(registration, Set.of()).contains(variantLabel);
  }

  Optional<ExecutionTargetId> refusedCopyStart(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return Optional.ofNullable(refusedCopyStarts.get(jobAttemptId))
        .filter(refusal -> refusal.registration().equals(registration))
        .map(RefusedStart::target);
  }

  Optional<ExecutionTargetId> takeRefusedEncodeStart(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return Optional.ofNullable(refusedEncodeStarts.get(jobAttemptId))
        .filter(refusal -> refusal.registration().equals(registration))
        .filter(refusal -> refusedEncodeStarts.remove(jobAttemptId, refusal))
        .map(RefusedStart::target);
  }

  private record RefusedStart(
      @NonNull StreamSessionRegistration registration, @NonNull ExecutionTargetId target) {}

  void forgetFailures(StreamSessionRegistration registration) {
    terminalFailures.remove(registration);
    hardwareEncoderFailures.remove(registration);
    refusedCopyStarts.values().removeIf(refusal -> refusal.registration().equals(registration));
    refusedEncodeStarts.values().removeIf(refusal -> refusal.registration().equals(registration));
  }

  void clearFailures() {
    terminalFailures.clear();
    hardwareEncoderFailures.clear();
    refusedCopyStarts.clear();
    refusedEncodeStarts.clear();
  }

  ReportedJobAttemptEnd endReportedJobAttempt(JobAttemptRoute route, UUID id) {
    return registered(route, id)
        .map(this::endReported)
        .orElseGet(ReportedJobAttemptEnd.Unknown::new);
  }

  ReportedJobAttemptEnd endReportedJobAttempt(
      JobAttemptRoute route, UUID id, Optional<ActiveJobAttempt> attempt) {
    return attempt
        .filter(expected -> expected.route == route && expected.id.equals(id))
        .or(() -> registered(route, id))
        .map(this::endReported)
        .orElseGet(ReportedJobAttemptEnd.Unknown::new);
  }

  private ReportedJobAttemptEnd endReported(ActiveJobAttempt attempt) {
    var ended = end(attempt);
    if (ended != ActiveJobAttempt.State.RUNNING) {
      return endOfNoRunningAttempt(ended);
    }

    wakeHeldRequests(attempt);
    return new ReportedJobAttemptEnd.Released(attempt);
  }

  // A worker reports the end of an attempt that the server stopped; any other is unknown.
  private static ReportedJobAttemptEnd endOfNoRunningAttempt(ActiveJobAttempt.State ended) {
    if (ended == ActiveJobAttempt.State.STOPPING) {
      return new ReportedJobAttemptEnd.StoppedByServer();
    }

    return new ReportedJobAttemptEnd.Unknown();
  }

  void releaseJobAttempt(ActiveJobAttempt attempt) {
    if (end(attempt) == ActiveJobAttempt.State.RUNNING) {
      wakeHeldRequests(attempt);
    }
  }

  private ActiveJobAttempt.State end(ActiveJobAttempt attempt) {
    var ended = attempt.end();
    forget(attempt, ended);
    if (ended == ActiveJobAttempt.State.RUNNING) {
      attempt.releaseUploads();
    }

    return ended;
  }

  private void forget(ActiveJobAttempt attempt, ActiveJobAttempt.State ended) {
    if (ended != ActiveJobAttempt.State.RESERVED) {
      assignments.remove(attempt.id, attempt);
    }
  }

  private void wakeHeldRequests(ActiveJobAttempt attempt) {
    heldRequests.wakeVariant(attempt.registration, attempt.job.getVariant().getVariantLabel());
  }

  // No registration monitor or operation lock here: a disconnect must not wait for a publication
  // or a blocked send. A publication already in flight still finishes.
  List<ActiveJobAttempt> drain(JobAttemptRoute route) {
    var drained = on(route).filter(this::abandon).toList();

    try {
      drained.forEach(this::wakeHeldRequests);
    } finally {
      drained.forEach(ActiveJobAttempt::releaseUploads);
    }

    return drained;
  }

  private boolean abandon(ActiveJobAttempt attempt) {
    var ended = attempt.abandon();
    forget(attempt, ended);
    return ended == ActiveJobAttempt.State.RUNNING;
  }

  Optional<ActiveJobAttempt> authorizedAttempt(
      JobAttemptRoute route, SegmentUploadMetadata metadata) {
    return route.withRegistrationLock(() ->
        activeAttempt(route, fromProto(metadata.getJobAttemptId()))
            .filter(attempt -> attempt.authorizes(metadata)));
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
    if (!attempt.authorizes(metadata)) {
      return Optional.empty();
    }

    return attempt.whileRunning(() -> publish(attempt, metadata, publish));
  }

  private AuthorizedPublication publish(
      ActiveJobAttempt attempt,
      SegmentUploadMetadata metadata,
      Supplier<SegmentPublication> publish) {
    var outcome = publish.get();
    if (outcome == SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS) {
      refuseDifferingInitialization(attempt, metadata);
    }

    return new AuthorizedPublication(outcome, attempt.job.getExecution().getStartSequenceNumber());
  }

  private void refuseDifferingInitialization(
      ActiveJobAttempt attempt, SegmentUploadMetadata metadata) {
    // Stopping under the lock that authorized this upload fences the attempt's later uploads.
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

    record PublishHardwareEncoderFailure(@NonNull ActiveJobAttempt attempt)
        implements StartReportFollowUp {}
  }

  StartReportFollowUp checkReportedEncoderBackend(
      JobAttemptRoute route, JobAttemptStarted started, BooleanSupplier routeIsCurrent) {
    return route.withRegistrationLock(() ->
        activeAttempt(route, fromProto(started.getJobAttemptId()))
            .map(attempt -> confirmEncoder(attempt, started, routeIsCurrent))
            .orElseGet(StartReportFollowUp.None::new));
  }

  // Dispatch sends an encode only to a worker that advertises the variant's pinned backend, so
  // the encoder that the attempt was dispatched for is the pin.
  private StartReportFollowUp confirmEncoder(
      ActiveJobAttempt attempt, JobAttemptStarted started, BooleanSupplier routeIsCurrent) {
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
    // The end of a stream session forgets its failures after it stopped its job attempts on the
    // current routes. Such a stop waits for this one, so the record comes first. On another route
    // the failure stays unrecorded, as nothing would forget it.
    var stop =
        stopIf(
            attempt,
            () ->
                softwareInPlace.isEmpty() || markHardwareEncoderFailureIf(attempt, routeIsCurrent));
    if (softwareInPlace.isPresent() && stop != ActiveJobAttempt.StopOutcome.REFUSED) {
      // The variant keeps the hardware pin of its first attempt, so it continues in software in
      // a new format attempt rather than on this attempt's output.
      log.info(
          "Worker session {} started job attempt {} on {} instead of the withdrawn {}; the"
              + " variant continues in software",
          attempt.route.workerSessionId,
          attempt.id,
          softwareInPlace.get().encoder(),
          pinned.encoder());
      return new StartReportFollowUp.PublishHardwareEncoderFailure(attempt);
    }

    if (stop != ActiveJobAttempt.StopOutcome.STOPPED) {
      return new StartReportFollowUp.None();
    }

    // The worker runs another encoder than it advertised, so no later attempt may rely on the
    // advertisement, including a replacement attempt of this variant.
    var withdrawn = encoders.withdraw(encoder);
    encoderBackendMismatches.increment();
    var job = attempt.job;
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
