package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls.storedSegmentName;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.JobAttemptEndedEvent;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

@Slf4j
final class JobAttempts {
  private static final String INITIALIZATION_SEGMENT_MISMATCH_METRIC =
      "streamarr.streaming.initialization_segment_mismatches";
  private static final String ENCODER_BACKEND_MISMATCH_METRIC =
      "streamarr.streaming.encoder_backend_mismatches";

  private final Map<UUID, ActiveJobAttempt> assignments = new ConcurrentHashMap<>();
  // Each entry lasts until its stream session ends. No single lock covers every thread that
  // records or reads failures, so each change replaces the record in one step.
  private final Map<StreamSessionRegistration, KnownFailures> failures = new ConcurrentHashMap<>();
  private final Counter initializationSegmentMismatches;
  private final Counter encoderBackendMismatches;
  private final HeldSegmentRequests heldRequests;
  private final ApplicationEventPublisher eventPublisher;

  JobAttempts(
      @NonNull HeldSegmentRequests heldRequests,
      @NonNull ApplicationEventPublisher eventPublisher,
      @NonNull MeterRegistry meterRegistry) {
    this.heldRequests = heldRequests;
    this.eventPublisher = eventPublisher;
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

  void sendViewerStatus(UUID id, ViewerStatusSource source) {
    Optional.ofNullable(assignments.get(id)).ifPresent(attempt -> attempt.sendViewerStatus(source));
  }

  boolean hasStarted(UUID id) {
    return Optional.ofNullable(assignments.get(id))
        .filter(ActiveJobAttempt::hasStarted)
        .isPresent();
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
      announceEnd(attempt);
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
    return endOnceRecorded(
        attempt,
        () -> {
          var failure = JobFailure.classify(attempt.job.getDecision(), failed);
          rememberFailure(attempt, failure);
          return new FailureReport.Released(new ReportedJobAttemptEnd.Released(attempt), failure);
        },
        FailureReport.Ignored::new);
  }

  /** The worker stopped the job attempt itself to make room, which is no failure (ADR 0089). */
  ReportedJobAttemptEnd endJobAttemptThatMadeRoom(JobAttemptRoute route, UUID id) {
    return registered(route, id)
        .map(this::endToMakeRoom)
        .orElseGet(ReportedJobAttemptEnd.Unknown::new);
  }

  private ReportedJobAttemptEnd endToMakeRoom(ActiveJobAttempt attempt) {
    var worker = attempt.route.executionTargetId();
    return endOnceRecorded(
        attempt,
        () -> {
          remember(attempt, known -> known.withStopToMakeRoom(attempt.id, worker));
          return new ReportedJobAttemptEnd.Released(attempt);
        },
        UnaryOperator.identity());
  }

  // Recovery sees a running job attempt as running until its end is recorded.
  private <T> T endOnceRecorded(
      ActiveJobAttempt attempt, Supplier<T> recordEnd, Function<ReportedJobAttemptEnd, T> ignored) {
    var claimed = attempt.claimEnd();
    if (claimed != ActiveJobAttempt.State.RUNNING) {
      forget(attempt, claimed);
      return ignored.apply(endOfNoRunningAttempt(claimed));
    }

    attempt.releaseUploads();
    try {
      return recordEnd.get();
    } finally {
      forget(attempt, claimed);
      announceEnd(attempt);
    }
  }

  private void rememberFailure(ActiveJobAttempt attempt, JobFailure failure) {
    var target = attempt.route.executionTargetId();
    switch (failure) {
      case JobFailure.Terminal terminal ->
          remember(attempt, known -> known.withTerminal(terminal.reason()));
      case JobFailure.Recovery.HARDWARE_ENCODER_FAILED ->
          markHardwareEncoderFailureIf(attempt, () -> true);
      case JobFailure.Recovery.COPY_CAP_REACHED ->
          remember(
              attempt,
              known ->
                  attempt.route.choosesPausesAndMakesRoom
                      ? known.withStartRefusedAsFull(attempt.id, target)
                      : known.withRefusedCopy(attempt.id, target));
      case JobFailure.Recovery.ENCODE_CAP_REACHED ->
          remember(attempt, known -> known.withStartRefusedAsFull(attempt.id, target));
      case JobFailure.Recovery.RETRY -> {
        // Nothing survives the attempt.
      }
    }
  }

  private void remember(ActiveJobAttempt attempt, UnaryOperator<KnownFailures> learned) {
    failures.compute(attempt.registration, (_, known) -> learned.apply(orNone(known)));
  }

  private static KnownFailures orNone(KnownFailures known) {
    return Objects.requireNonNullElse(known, KnownFailures.NONE);
  }

  // Answers whether it recorded this failure. The condition and the record are one step for
  // forgetFailures, which removes the same entry.
  private boolean markHardwareEncoderFailureIf(
      ActiveJobAttempt attempt, BooleanSupplier condition) {
    var job = attempt.job;
    attempt.route.encoders.recordHardwareFailure(job.getDecision().getVideo().getCodecFamily());
    var recorded = new AtomicBoolean();
    failures.compute(
        attempt.registration,
        (_, known) -> {
          if (!condition.getAsBoolean()) {
            return known;
          }

          recorded.set(true);
          return orNone(known).withFailedHardwareEncoderOf(job.getVariant().getVariantLabel());
        });
    return recorded.get();
  }

  private KnownFailures knownFailures(StreamSessionRegistration registration) {
    return failures.getOrDefault(registration, KnownFailures.NONE);
  }

  Optional<TranscodeFailure> terminalFailure(StreamSessionRegistration registration) {
    return knownFailures(registration).terminal();
  }

  boolean hasHardwareEncoderFailed(StreamSessionRegistration registration, String variantLabel) {
    return knownFailures(registration).hasHardwareEncoderFailed(variantLabel);
  }

  Optional<ExecutionTargetId> refusedCopyStart(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return knownFailures(registration).refusedCopy(jobAttemptId);
  }

  Optional<ExecutionTargetId> takeStartRefusedAsFull(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return take(
        registration,
        known -> known.startRefusedAsFull(jobAttemptId),
        known -> known.withoutStartRefusedAsFull(jobAttemptId));
  }

  Optional<ExecutionTargetId> takeStopToMakeRoom(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return take(
        registration,
        known -> known.stopToMakeRoom(jobAttemptId),
        known -> known.withoutStopToMakeRoom(jobAttemptId));
  }

  private Optional<ExecutionTargetId> take(
      StreamSessionRegistration registration,
      Function<KnownFailures, Optional<ExecutionTargetId>> worker,
      UnaryOperator<KnownFailures> remaining) {
    var taken = new AtomicReference<Optional<ExecutionTargetId>>(Optional.empty());
    failures.computeIfPresent(
        registration,
        (_, known) -> {
          taken.set(worker.apply(known));
          return remaining.apply(known);
        });
    return taken.get();
  }

  void forgetFailures(StreamSessionRegistration registration) {
    failures.remove(registration);
  }

  void clearFailures() {
    failures.clear();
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

    announceEnd(attempt);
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
      announceEnd(attempt);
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

  // No worker was told that an unconfirmed job attempt runs. During a shutdown the listeners close
  // before the worker sessions do.
  private void announceEnd(ActiveJobAttempt attempt) {
    heldRequests.wakeVariant(attempt.registration, attempt.job.getVariant().getVariantLabel());
    if (attempt.wasConfirmed() && !heldRequests.isShuttingDown()) {
      eventPublisher.publishEvent(new JobAttemptEndedEvent(attempt.registration));
    }
  }

  // No registration monitor or transition lock here: a disconnect must not wait for a blocked send.
  // A publication already in flight still finishes.
  List<ActiveJobAttempt> drain(JobAttemptRoute route) {
    var drained = on(route).filter(this::abandon).toList();

    try {
      drained.forEach(this::announceEnd);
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

    return attempt.publishIfRunning(() -> publish(attempt, metadata, publish));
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
    // Stopping under the upload lock that authorized this upload fences the attempt's later ones.
    // Its initialization segment comes first (ADR 0037), so no media segment of it is published
    // yet; a stop, a report or a disconnect may have ended it.
    var jobAttemptId = fromProto(metadata.getJobAttemptId());
    var stopped = tryStop(attempt);
    if (!stopped && !attempt.isLost()) {
      // A stop or a report ended the attempt first, so no player needs its output.
      return;
    }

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

    record PublishConfirmedStart(@NonNull ActiveJobAttempt attempt)
        implements StartReportFollowUp {}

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

  private static StartReportFollowUp confirmStart(ActiveJobAttempt attempt) {
    attempt.confirmStart();
    return new StartReportFollowUp.PublishConfirmedStart(attempt);
  }

  // Dispatch sends an encode only to a worker that advertises the variant's pinned backend, so
  // the encoder that the attempt was dispatched for is the pin.
  private StartReportFollowUp confirmEncoder(
      ActiveJobAttempt attempt, JobAttemptStarted started, BooleanSupplier routeIsCurrent) {
    if (!(attempt.dispatch instanceof VariantDispatch.Encode(var encoder))) {
      return confirmStart(attempt);
    }

    var encoders = attempt.route.encoders;
    var pinned = encoder.backend();
    var reported =
        Optional.of(started)
            .filter(JobAttemptStarted::hasEncoderBackend)
            .map(JobAttemptStarted::getEncoderBackend)
            .flatMap(RemoteEncoderBackendMapper::encoderBackend);
    if (reported.equals(Optional.of(pinned))) {
      return confirmStart(attempt);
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
    if (softwareInPlace.isPresent()
        && (stop == ActiveJobAttempt.StopOutcome.STOPPED
            || stop == ActiveJobAttempt.StopOutcome.DRAINED)) {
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
